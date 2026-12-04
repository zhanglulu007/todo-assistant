package com.todoassistant.ui.editor

import android.content.Intent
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
import com.todoassistant.domain.TodoJson
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.UuidV7
import com.todoassistant.platform.ReliabilityCheckId
import com.todoassistant.platform.ReliabilityInspector
import com.todoassistant.ui.common.ErrorText
import com.todoassistant.ui.common.UiEventBus
import com.todoassistant.ui.quickadd.QuickAddDraftPayload
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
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

enum class RepeatPresetKind(val labelZh: String) {
    NEVER("永不"),
    DAILY("每天"),
    WORKDAY("法定工作日"),
    WEEKLY("每周"),
    MONTHLY("每月"),
    YEARLY("每年"),
    LUNAR("农历每年"),
    INTERVAL("完成后每隔 N 天"),
    CUSTOM_RAW("自定义规则"),
}

/**
 * Pure RRULE round-trip codec for the Task Editor (E-04).
 * Preserves advanced RFC 5545 rules (UNTIL, BYSETPOS, ordinal BYDAY like 2SU, BYMONTH) losslessly
 * unless the user explicitly modifies the repeat settings in the editor.
 */
object TaskEditorRruleCodec {
    private val KNOWN_KEYS = setOf("FREQ", "INTERVAL", "BYDAY", "BYMONTHDAY", "COUNT")
    private val PLAIN_WEEKDAY_REGEX = Regex("^(MO|TU|WE|TH|FR|SA|SU)$")

    data class ParsedEditorRrule(
        val frequency: RruleFrequency,
        val interval: Int,
        val weekdays: Set<RruleWeekday>,
        val monthDay: Int,
        val count: Int?,
        val hasUnsupportedFeatures: Boolean,
        val rawOriginal: String?,
    )

    fun parse(raw: String?, defaultMonthDay: Int): ParsedEditorRrule {
        val cleaned = raw?.trim()?.removePrefix("RRULE:")?.takeIf { it.isNotBlank() }
        if (cleaned == null) {
            return ParsedEditorRrule(
                frequency = RruleFrequency.WEEKLY,
                interval = 1,
                weekdays = setOf(RruleWeekday.MO, RruleWeekday.WE, RruleWeekday.FR),
                monthDay = defaultMonthDay,
                count = null,
                hasUnsupportedFeatures = false,
                rawOriginal = null,
            )
        }
        val parts = cleaned.split(";").mapNotNull { kv ->
            val idx = kv.indexOf('=')
            if (idx > 0) kv.substring(0, idx).trim().uppercase() to kv.substring(idx + 1).trim().uppercase() else null
        }.toMap()

        val unknownKeys = parts.keys.any { it !in KNOWN_KEYS }
        val byDayTokens = parts["BYDAY"]?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val hasOrdinalByDay = byDayTokens.any { !PLAIN_WEEKDAY_REGEX.matches(it) }
        val freq = RruleFrequency.entries.firstOrNull { it.rfcName == parts["FREQ"] }
        val monthlyWithByDay = freq == RruleFrequency.MONTHLY && byDayTokens.isNotEmpty()
        val multiMonthDays = parts["BYMONTHDAY"]?.contains(",") == true
        val unsupported = unknownKeys || hasOrdinalByDay || freq == null || monthlyWithByDay || multiMonthDays

        val safeFreq = freq ?: RruleFrequency.WEEKLY
        val interval = parts["INTERVAL"]?.toIntOrNull()?.coerceIn(1, 99) ?: 1
        val weekdays = byDayTokens
            .mapNotNull { code -> RruleWeekday.entries.firstOrNull { it.rfcCode == code.takeLast(2) } }
            .toSet()
            .takeIf { it.isNotEmpty() }
            ?: setOf(RruleWeekday.MO, RruleWeekday.WE, RruleWeekday.FR)
        val monthDay = parts["BYMONTHDAY"]?.split(",")?.firstOrNull()?.toIntOrNull() ?: defaultMonthDay
        val count = parts["COUNT"]?.toIntOrNull()

        return ParsedEditorRrule(
            frequency = safeFreq,
            interval = interval,
            weekdays = weekdays,
            monthDay = monthDay,
            count = count,
            hasUnsupportedFeatures = unsupported,
            rawOriginal = cleaned,
        )
    }

    fun build(
        frequency: RruleFrequency,
        interval: Int,
        weekdays: Set<RruleWeekday>,
        monthDay: Int,
        count: Int?,
        preserveRawOriginal: String? = null,
    ): String {
        if (!preserveRawOriginal.isNullOrBlank()) {
            return preserveRawOriginal
        }
        val parts = ArrayList<String>()
        parts.add("FREQ=${frequency.rfcName}")
        val safeInterval = interval.coerceIn(1, 99)
        if (safeInterval > 1) {
            parts.add("INTERVAL=$safeInterval")
        }
        when (frequency) {
            RruleFrequency.WEEKLY -> {
                val ordered = RruleWeekday.entries.filter { it in weekdays }
                if (ordered.isNotEmpty()) {
                    parts.add("BYDAY=${ordered.joinToString(",") { it.rfcCode }}")
                }
            }

            RruleFrequency.MONTHLY -> {
                val md = if (monthDay == -1) -1 else monthDay.coerceIn(1, 31)
                parts.add("BYMONTHDAY=$md")
            }

            RruleFrequency.DAILY, RruleFrequency.YEARLY -> Unit
        }
        if (count != null && count > 0) {
            parts.add("COUNT=$count")
        }
        return parts.joinToString(";")
    }
}

private data class EditorComparableSnapshot(
    val title: String,
    val notes: String,
    val dateEnabled: Boolean,
    val deadlineEnabled: Boolean,
    val repeatPreset: RepeatPresetKind,
    val date: LocalDate,
    val time: LocalTime,
    val rruleFrequency: RruleFrequency,
    val rruleInterval: Int,
    val rruleWeekdays: Set<RruleWeekday>,
    val rruleMonthDay: Int,
    val rruleCountText: String,
    val intervalDays: Int,
    val timerMinutes: Int,
    val isTimerTask: Boolean,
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
    val taskNotFound: Boolean = false,
    val isSaving: Boolean = false,
    val hasUnsavedChanges: Boolean = false,
    val title: String = "",
    val notes: String = "",
    // Layered iOS Reminders switches (02 §6.2) -> derive TriggerType cleanly
    val dateEnabled: Boolean = true,
    val deadlineEnabled: Boolean = false,
    val repeatPreset: RepeatPresetKind = RepeatPresetKind.NEVER,
    val isTimerTask: Boolean = false,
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
    val originalUnsupportedRrule: String? = null,
    val rruleEditedByUser: Boolean = false,
    // Interval fields
    val intervalDays: Int = 7,
    val intervalDaysText: String = "7",
    // Timer fields (fallback if editing a timer directly)
    val timerMinutes: Int = 30,
    val timerMinutesText: String = "30",
    // Deadline fields
    val leadReminders: Set<Int> = setOf(1440, 120),
    // Lunar fields
    val lunarMonth: Int = 8,
    val lunarDay: Int = 15,
    val lunarIsLeap: Boolean = false,
    // Alert & Calendar
    val ackMode: AckMode = AckMode.NOTIFY,
    val nagIntervalMinutes: Int = NagPolicy.DEFAULT_INTERVAL_MINUTES,
    val nagMaxCount: Int = NagPolicy.DEFAULT_MAX_COUNT,
    val nagGraceMinutes: Int = NagPolicy.DEFAULT_GRACE_MINUTES,
    val calendarMode: CalendarMode = CalendarMode.DISPLAY,
    // Organize
    val subtasks: List<SubtaskItem> = emptyList(),
    val selectedTagIds: Set<String> = emptySet(),
    val archived: Boolean = false,
    // Permissions & errors (E-09: split inline titleError vs saveError)
    val canUseFullScreenIntent: Boolean = true,
    val titleError: String? = null,
    val titleErrorEventId: Int = 0,
    val saveError: String? = null,
    val saveErrorEventId: Int = 0,
) {
    val timeOfDayMinutes: Int
        get() = time.hour * 60 + time.minute

    val derivedTriggerType: TriggerType
        get() = when {
            isTimerTask -> TriggerType.TIMER
            !dateEnabled -> TriggerType.INBOX
            deadlineEnabled -> TriggerType.DEADLINE
            else -> when (repeatPreset) {
                RepeatPresetKind.NEVER -> TriggerType.ONCE
                RepeatPresetKind.WORKDAY -> TriggerType.WORKDAY
                RepeatPresetKind.LUNAR -> TriggerType.LUNAR
                RepeatPresetKind.INTERVAL -> TriggerType.INTERVAL
                RepeatPresetKind.DAILY,
                RepeatPresetKind.WEEKLY,
                RepeatPresetKind.MONTHLY,
                RepeatPresetKind.YEARLY,
                RepeatPresetKind.CUSTOM_RAW -> TriggerType.RRULE
            }
        }

    fun buildRruleString(): String {
        val preserveRaw = if (!rruleEditedByUser && !originalUnsupportedRrule.isNullOrBlank()) {
            originalUnsupportedRrule
        } else {
            null
        }
        val freq = when (repeatPreset) {
            RepeatPresetKind.DAILY -> RruleFrequency.DAILY
            RepeatPresetKind.WEEKLY -> RruleFrequency.WEEKLY
            RepeatPresetKind.MONTHLY -> RruleFrequency.MONTHLY
            RepeatPresetKind.YEARLY -> RruleFrequency.YEARLY
            else -> rruleFrequency
        }
        val safeInterval = (rruleIntervalText.toIntOrNull() ?: rruleInterval).coerceIn(1, 99)
        val md = if (rruleMonthDay == -1) {
            -1
        } else {
            (rruleMonthDayText.toIntOrNull() ?: rruleMonthDay).coerceIn(1, 31)
        }
        return TaskEditorRruleCodec.build(
            frequency = freq,
            interval = safeInterval,
            weekdays = rruleWeekdays,
            monthDay = md,
            count = rruleCountText.trim().toIntOrNull(),
            preserveRawOriginal = preserveRaw,
        )
    }

    fun isScheduledInPast(nowMs: Long = System.currentTimeMillis()): Boolean {
        val type = derivedTriggerType
        if (type != TriggerType.ONCE && type != TriggerType.DEADLINE) return false
        val zone = RecurrenceEngine.safeZoneId(timezone)
        val epochMs = ZonedDateTime.of(date, time, zone).toInstant().toEpochMilli()
        return epochMs < nowMs - 30_000L
    }
}

private fun TaskEditorUiState.toComparableSnapshot() = EditorComparableSnapshot(
    title = title,
    notes = notes,
    dateEnabled = dateEnabled,
    deadlineEnabled = deadlineEnabled,
    repeatPreset = repeatPreset,
    date = date,
    time = time,
    rruleFrequency = rruleFrequency,
    rruleInterval = rruleInterval,
    rruleWeekdays = rruleWeekdays,
    rruleMonthDay = rruleMonthDay,
    rruleCountText = rruleCountText,
    intervalDays = intervalDays,
    timerMinutes = timerMinutes,
    isTimerTask = isTimerTask,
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
    private val reliabilityInspector: ReliabilityInspector,
    private val uiEventBus: UiEventBus,
) : ViewModel() {

    private val editingTaskId: String? = savedStateHandle.get<String>("taskId")?.takeIf { it.isNotBlank() }
    private val defaultTypeWire: String? = savedStateHandle.get<String>("defaultType")?.takeIf { it.isNotBlank() }
    private val draftJsonArg: String? = savedStateHandle.get<String>("draft")?.takeIf { it.isNotBlank() }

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

    fun refreshFullScreenPermission() {
        _uiState.update { it.copy(canUseFullScreenIntent = reliabilityInspector.canUseFullScreenIntent()) }
    }

    fun createFullScreenIntentSettingsIntent(): Intent =
        reliabilityInspector.createActionIntent(ReliabilityCheckId.FULL_SCREEN_AND_ALARM)

    private fun updateForm(transform: (TaskEditorUiState) -> TaskEditorUiState) {
        _uiState.update { prev ->
            val next = transform(prev)
            val dirty = initialSnapshot != null && next.toComparableSnapshot() != initialSnapshot
            next.copy(hasUnsavedChanges = dirty)
        }
    }

    private suspend fun initNewTask() {
        val defaults = preferencesRepository.getDefaultReminderSettings()
        val defaultLeads = preferencesRepository.defaultLeadRemindersFlow.first().toSet()
        val draftPayload = draftJsonArg?.let { raw ->
            runCatching { TodoJson.json.decodeFromString<QuickAddDraftPayload>(raw) }.getOrNull()
        }
        val initialType = draftPayload?.triggerTypeWire?.let {
            runCatching { TriggerType.fromWireName(it) }.getOrNull()
        } ?: defaultTypeWire?.let {
            runCatching { TriggerType.fromWireName(it) }.getOrNull()
        } ?: TriggerType.ONCE

        val zone = ZoneId.systemDefault()
        val nowZdt = ZonedDateTime.now(zone)
        val defaultTarget = draftPayload?.dueAtMs?.let { Instant.ofEpochMilli(it).atZone(zone) }
            ?: nowZdt.plusHours(1).withMinute(0).withSecond(0).withNano(0)
        val parsedRrule = TaskEditorRruleCodec.parse(draftPayload?.rrule, defaultTarget.dayOfMonth)
        val initialAck = draftPayload?.ackModeWire?.let {
            runCatching { AckMode.fromWireName(it) }.getOrNull()
        } ?: if (initialType == TriggerType.TIMER) {
            preferencesRepository.getTimerDefaultAckMode()
        } else {
            defaults.defaultAckMode
        }

        val repeatPreset = mapTriggerToRepeatPreset(initialType, parsedRrule)
        val initial = TaskEditorUiState(
            isEditing = false,
            isLoading = false,
            title = draftPayload?.title.orEmpty(),
            notes = draftPayload?.notes.orEmpty(),
            dateEnabled = initialType != TriggerType.INBOX && initialType != TriggerType.TIMER,
            deadlineEnabled = initialType == TriggerType.DEADLINE,
            repeatPreset = repeatPreset,
            isTimerTask = initialType == TriggerType.TIMER,
            date = defaultTarget.toLocalDate(),
            time = draftPayload?.timeOfDayMinutes?.let { LocalTime.of(it / 60, it % 60) } ?: defaultTarget.toLocalTime(),
            timezone = zone.id,
            rruleFrequency = parsedRrule.frequency,
            rruleInterval = parsedRrule.interval,
            rruleIntervalText = parsedRrule.interval.toString(),
            rruleWeekdays = parsedRrule.weekdays,
            rruleMonthDay = parsedRrule.monthDay,
            rruleMonthDayText = parsedRrule.monthDay.coerceIn(1, 31).toString(),
            intervalDays = (draftPayload?.intervalDays ?: 7).coerceIn(1, 365),
            intervalDaysText = (draftPayload?.intervalDays ?: 7).coerceIn(1, 365).toString(),
            timerMinutes = (draftPayload?.timerMinutes ?: 30).coerceIn(1, 1440),
            timerMinutesText = (draftPayload?.timerMinutes ?: 30).coerceIn(1, 1440).toString(),
            leadReminders = defaultLeads.ifEmpty { setOf(1440, 120) },
            ackMode = initialAck,
            nagIntervalMinutes = defaults.defaultNagIntervalMinutes,
            nagMaxCount = defaults.defaultNagMaxCount,
            calendarMode = defaults.defaultCalendarMode,
            canUseFullScreenIntent = reliabilityInspector.canUseFullScreenIntent(),
        )
        initialSnapshot = initial.toComparableSnapshot()
        _uiState.value = initial
    }

    private suspend fun loadExistingTask(taskId: String) {
        val task = todoRepository.getTaskById(taskId)
        if (task == null || task.deleted) {
            // E-10: Never silently fall back to "new task" if edited task was deleted!
            _uiState.value = TaskEditorUiState(isLoading = false, taskNotFound = true)
            uiEventBus.showMessage("该任务已被删除")
            return
        }
        val tagIds = todoRepository.getTaskTagIds(taskId)
        val zone = RecurrenceEngine.safeZoneId(task.timezone)

        // E-02: For INTERVAL tasks, load the current pending occurrence as "下次提醒"
        val pendingIntervalDueMs = if (task.triggerType == TriggerType.INTERVAL) {
            todoRepository.observeAllOccurrencesWithTasks().first()
                .firstOrNull { it.task.id == taskId && !it.occurrence.state.isTerminal }
                ?.let { it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs }
        } else {
            null
        }

        val anchorMs = pendingIntervalDueMs ?: task.dueAtMs
        val dueZdt = anchorMs?.let { Instant.ofEpochMilli(it).atZone(zone) }
        val date = dueZdt?.toLocalDate() ?: LocalDate.now(zone)
        val time = when {
            task.timeOfDayMinutes != null -> LocalTime.of(task.timeOfDayMinutes / 60, task.timeOfDayMinutes % 60)
            dueZdt != null -> LocalTime.of(dueZdt.hour, dueZdt.minute)
            else -> LocalTime.of(9, 0)
        }
        val parsedRrule = TaskEditorRruleCodec.parse(task.rrule, date.dayOfMonth)
        val intervalDays = (task.intervalDays ?: 7).coerceIn(1, 365)
        val timerMinutes = (task.timerMinutes ?: 30).coerceIn(1, 1440)
        val monthDayText = if (parsedRrule.monthDay == -1) {
            date.dayOfMonth.toString()
        } else {
            parsedRrule.monthDay.coerceIn(1, 31).toString()
        }
        val repeatPreset = mapTriggerToRepeatPreset(task.triggerType, parsedRrule)

        val initial = TaskEditorUiState(
            isEditing = true,
            taskId = task.id,
            isLoading = false,
            title = task.title,
            notes = task.notes,
            dateEnabled = task.triggerType != TriggerType.INBOX && task.triggerType != TriggerType.TIMER,
            deadlineEnabled = task.triggerType == TriggerType.DEADLINE,
            repeatPreset = repeatPreset,
            isTimerTask = task.triggerType == TriggerType.TIMER,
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
            originalUnsupportedRrule = if (parsedRrule.hasUnsupportedFeatures) parsedRrule.rawOriginal else null,
            rruleEditedByUser = false,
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
            canUseFullScreenIntent = reliabilityInspector.canUseFullScreenIntent(),
        )
        initialSnapshot = initial.toComparableSnapshot()
        _uiState.value = initial
    }

    private fun mapTriggerToRepeatPreset(type: TriggerType, rrule: TaskEditorRruleCodec.ParsedEditorRrule): RepeatPresetKind =
        when (type) {
            TriggerType.WORKDAY -> RepeatPresetKind.WORKDAY
            TriggerType.LUNAR -> RepeatPresetKind.LUNAR
            TriggerType.INTERVAL -> RepeatPresetKind.INTERVAL
            TriggerType.RRULE -> if (rrule.hasUnsupportedFeatures) {
                RepeatPresetKind.CUSTOM_RAW
            } else {
                when (rrule.frequency) {
                    RruleFrequency.DAILY -> RepeatPresetKind.DAILY
                    RruleFrequency.WEEKLY -> RepeatPresetKind.WEEKLY
                    RruleFrequency.MONTHLY -> RepeatPresetKind.MONTHLY
                    RruleFrequency.YEARLY -> RepeatPresetKind.YEARLY
                }
            }

            else -> RepeatPresetKind.NEVER
        }

    fun updateTitle(value: String) = updateForm { it.copy(title = value, titleError = null) }
    fun updateNotes(value: String) = updateForm { it.copy(notes = value) }

    fun setDateEnabled(enabled: Boolean) = updateForm { state ->
        state.copy(
            dateEnabled = enabled,
            deadlineEnabled = if (!enabled) false else state.deadlineEnabled,
            repeatPreset = if (!enabled) RepeatPresetKind.NEVER else state.repeatPreset,
        )
    }

    fun setDeadlineEnabled(enabled: Boolean) = updateForm { state ->
        state.copy(
            dateEnabled = if (enabled) true else state.dateEnabled,
            deadlineEnabled = enabled,
            repeatPreset = if (enabled) RepeatPresetKind.NEVER else state.repeatPreset,
        )
    }

    fun selectRepeatPreset(preset: RepeatPresetKind) = updateForm { state ->
        val freq = when (preset) {
            RepeatPresetKind.DAILY -> RruleFrequency.DAILY
            RepeatPresetKind.WEEKLY -> RruleFrequency.WEEKLY
            RepeatPresetKind.MONTHLY -> RruleFrequency.MONTHLY
            RepeatPresetKind.YEARLY -> RruleFrequency.YEARLY
            else -> state.rruleFrequency
        }
        state.copy(
            dateEnabled = true,
            deadlineEnabled = if (preset != RepeatPresetKind.NEVER) false else state.deadlineEnabled,
            repeatPreset = preset,
            rruleFrequency = freq,
            rruleEditedByUser = preset != RepeatPresetKind.CUSTOM_RAW,
        )
    }

    // E-07: Only sync rruleMonthDay when it previously matched state.date.dayOfMonth!
    fun updateDate(newDate: LocalDate) = updateForm { state ->
        val shouldSyncMonthDay = state.rruleMonthDay != -1 && state.rruleMonthDay == state.date.dayOfMonth
        if (shouldSyncMonthDay) {
            state.copy(
                date = newDate,
                rruleMonthDay = newDate.dayOfMonth,
                rruleMonthDayText = newDate.dayOfMonth.toString(),
            )
        } else {
            state.copy(date = newDate)
        }
    }

    fun updateTime(time: LocalTime) = updateForm { it.copy(time = time) }

    fun applyQuickPreset(date: LocalDate, time: LocalTime) = updateForm {
        it.copy(dateEnabled = true, date = date, time = time)
    }

    // E-05: One-tap fix when user picked a time already in the past
    fun moveToTomorrowSameTime() = updateForm { state ->
        val tomorrow = LocalDate.now(RecurrenceEngine.safeZoneId(state.timezone)).plusDays(1)
        state.copy(date = tomorrow)
    }

    fun updateRruleIntervalText(raw: String) = updateForm { state ->
        val digits = raw.filter { it.isDigit() }.take(2)
        val parsed = digits.toIntOrNull()?.coerceIn(1, 99)
        state.copy(
            rruleIntervalText = digits,
            rruleInterval = parsed ?: state.rruleInterval,
            rruleEditedByUser = true,
        )
    }

    fun updateRruleInterval(interval: Int) = updateForm {
        val clamped = interval.coerceIn(1, 99)
        it.copy(rruleInterval = clamped, rruleIntervalText = clamped.toString(), rruleEditedByUser = true)
    }

    fun toggleRruleWeekday(day: RruleWeekday) = updateForm { state ->
        val next = if (day in state.rruleWeekdays && state.rruleWeekdays.size > 1) {
            state.rruleWeekdays - day
        } else {
            state.rruleWeekdays + day
        }
        state.copy(rruleWeekdays = next, rruleEditedByUser = true)
    }

    fun updateRruleMonthDayText(raw: String) = updateForm { state ->
        val digits = raw.filter { it.isDigit() }.take(2)
        val parsed = digits.toIntOrNull()?.coerceIn(1, 31)
        state.copy(
            rruleMonthDayText = digits,
            rruleMonthDay = parsed ?: if (state.rruleMonthDay == -1) state.date.dayOfMonth else state.rruleMonthDay,
            rruleEditedByUser = true,
        )
    }

    fun updateRruleMonthDay(day: Int) = updateForm { state ->
        if (day == -1) {
            state.copy(rruleMonthDay = -1, rruleEditedByUser = true)
        } else {
            val clamped = day.coerceIn(1, 31)
            state.copy(rruleMonthDay = clamped, rruleMonthDayText = clamped.toString(), rruleEditedByUser = true)
        }
    }

    fun updateRruleCountText(text: String) = updateForm {
        it.copy(rruleCountText = text.filter { ch -> ch.isDigit() }.take(3), rruleEditedByUser = true)
    }

    fun updateIntervalDaysText(raw: String) = updateForm { state ->
        val digits = raw.filter { it.isDigit() }.take(3)
        val parsed = digits.toIntOrNull()?.coerceIn(1, 365)
        state.copy(intervalDaysText = digits, intervalDays = parsed ?: state.intervalDays)
    }

    fun updateIntervalDays(days: Int) = updateForm {
        val clamped = days.coerceIn(1, 365)
        it.copy(intervalDays = clamped, intervalDaysText = clamped.toString())
    }

    fun updateTimerMinutesText(raw: String) = updateForm { state ->
        val digits = raw.filter { it.isDigit() }.take(4)
        val parsed = digits.toIntOrNull()?.coerceIn(1, 1440)
        state.copy(timerMinutesText = digits, timerMinutes = parsed ?: state.timerMinutes)
    }

    fun updateTimerMinutes(minutes: Int) = updateForm {
        val clamped = minutes.coerceIn(1, 1440)
        it.copy(timerMinutes = clamped, timerMinutesText = clamped.toString())
    }

    // E-06: Toggle preset or add custom lead reminder minutes
    fun toggleLeadReminder(minutes: Int) = updateForm { state ->
        val next = if (minutes in state.leadReminders) state.leadReminders - minutes else state.leadReminders + minutes
        state.copy(leadReminders = next)
    }

    fun addCustomLeadReminder(minutes: Int) = updateForm { state ->
        if (minutes <= 0) state else state.copy(leadReminders = state.leadReminders + minutes)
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

    fun updateSubtaskTitle(subtaskId: String, newTitle: String) = updateForm { state ->
        state.copy(
            subtasks = state.subtasks.map { if (it.id == subtaskId) it.copy(title = newTitle) else it },
        )
    }

    fun moveSubtask(subtaskId: String, delta: Int) = updateForm { state ->
        val list = state.subtasks.toMutableList()
        val idx = list.indexOfFirst { it.id == subtaskId }
        val target = (idx + delta).coerceIn(0, list.lastIndex)
        if (idx < 0 || idx == target) return@updateForm state
        val moved = list.removeAt(idx)
        list.add(target, moved)
        state.copy(subtasks = list.mapIndexed { i, item -> item.copy(sortOrder = i) })
    }

    fun toggleSubtaskDraft(subtaskId: String) = updateForm { state ->
        state.copy(subtasks = state.subtasks.map { if (it.id == subtaskId) it.copy(done = !it.done) else it })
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

    private fun buildTaskDraft(state: TaskEditorUiState, archivedOverride: Boolean? = null): TaskDraft {
        val triggerType = state.derivedTriggerType
        val resolvedIntervalDays = (state.intervalDaysText.toIntOrNull() ?: state.intervalDays).coerceIn(1, 365)
        val resolvedTimerMinutes = (state.timerMinutesText.toIntOrNull() ?: state.timerMinutes).coerceIn(1, 1440)
        val resolvedCalendarMode = if (triggerType == TriggerType.INBOX || triggerType == TriggerType.TIMER) {
            CalendarMode.OFF
        } else {
            state.calendarMode
        }
        val zone = RecurrenceEngine.safeZoneId(state.timezone)
        val combinedEpochMs = ZonedDateTime.of(state.date, state.time, zone).toInstant().toEpochMilli()

        return TaskDraft(
            title = state.title.trim(),
            notes = state.notes.trim(),
            triggerType = triggerType,
            rrule = if (triggerType == TriggerType.RRULE) state.buildRruleString() else null,
            intervalDays = if (triggerType == TriggerType.INTERVAL) resolvedIntervalDays else null,
            timerMinutes = if (triggerType == TriggerType.TIMER) resolvedTimerMinutes else null,
            dueAtMs = when (triggerType) {
                TriggerType.ONCE, TriggerType.RRULE, TriggerType.DEADLINE, TriggerType.INTERVAL -> combinedEpochMs
                TriggerType.TIMER, TriggerType.LUNAR, TriggerType.WORKDAY, TriggerType.INBOX -> null
            },
            timeOfDayMinutes = when (triggerType) {
                TriggerType.INTERVAL, TriggerType.LUNAR, TriggerType.WORKDAY -> state.timeOfDayMinutes
                else -> null
            },
            timezone = state.timezone,
            leadReminders = if (triggerType == TriggerType.DEADLINE) {
                state.leadReminders.sortedDescending()
            } else {
                emptyList()
            },
            lunarMonth = if (triggerType == TriggerType.LUNAR) state.lunarMonth else null,
            lunarDay = if (triggerType == TriggerType.LUNAR) state.lunarDay else null,
            lunarIsLeap = if (triggerType == TriggerType.LUNAR) state.lunarIsLeap else false,
            ackMode = if (triggerType == TriggerType.INBOX) AckMode.NOTIFY else state.ackMode,
            nagPolicy = NagPolicy(
                intervalMinutes = state.nagIntervalMinutes.coerceAtLeast(1),
                maxCount = state.nagMaxCount.coerceAtLeast(0),
                graceMinutes = state.nagGraceMinutes.coerceAtLeast(0),
            ),
            calendarMode = resolvedCalendarMode,
            subtasks = state.subtasks.filter { it.title.isNotBlank() },
            tagIds = state.selectedTagIds,
            archived = archivedOverride ?: state.archived,
        )
    }

    fun save(onSuccess: () -> Unit) {
        val state = _uiState.value
        val trimmedTitle = state.title.trim()
        if (trimmedTitle.isEmpty()) {
            // E-09: Inline error only (focus + scroll to top), no Snackbar!
            _uiState.update {
                it.copy(
                    titleError = "请输入待办标题",
                    titleErrorEventId = it.titleErrorEventId + 1,
                )
            }
            return
        }
        if (state.isSaving) return

        _uiState.update { it.copy(isSaving = true, titleError = null, saveError = null) }
        val draft = buildTaskDraft(state)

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
                        saveError = ErrorText.from(err, "保存失败，请重试"),
                        saveErrorEventId = it.saveErrorEventId + 1,
                    )
                }
            }
        }
    }

    // E-08: Save & Archive OR Archive-only with Undo
    fun archiveTask(saveChangesFirst: Boolean, onDone: () -> Unit) {
        val state = _uiState.value
        val taskId = state.taskId ?: return
        val nextArchived = !state.archived
        viewModelScope.launch {
            runCatching {
                if (saveChangesFirst && state.title.isNotBlank()) {
                    todoRepository.updateTask(taskId, buildTaskDraft(state, archivedOverride = nextArchived))
                    uiEventBus.showMessage(if (nextArchived) "已保存并归档" else "已保存并恢复")
                } else {
                    val token = todoRepository.setTaskArchivedWithUndo(taskId, nextArchived)
                    val verb = if (nextArchived) "已归档" else "已恢复"
                    uiEventBus.showMessage("$verb「${state.title.trim()}」", undoToken = token)
                }
                onDone()
            }.onFailure { err ->
                uiEventBus.showError(err, "归档失败")
            }
        }
    }

    fun deleteTask(onDone: () -> Unit) {
        val state = _uiState.value
        val taskId = state.taskId ?: return
        viewModelScope.launch {
            runCatching {
                val token = todoRepository.softDeleteTaskWithUndo(taskId)
                uiEventBus.showMessage("已删除「${state.title.trim()}」", undoToken = token)
                onDone()
            }.onFailure { err ->
                uiEventBus.showError(err, "删除失败")
            }
        }
    }
}
