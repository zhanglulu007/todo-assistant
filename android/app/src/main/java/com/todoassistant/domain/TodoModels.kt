package com.todoassistant.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class TriggerType(val wireName: String, val labelZh: String) {
    ONCE("once", "一次性"),
    RRULE("rrule", "固定周期"),
    INTERVAL("interval", "完成后间隔"),
    TIMER("timer", "计时模板"),
    DEADLINE("deadline", "截止日"),
    LUNAR("lunar", "农历"),
    WORKDAY("workday", "工作日"),
    INBOX("inbox", "收件箱"),
    ;

    companion object {
        fun fromWireName(value: String): TriggerType =
            entries.firstOrNull { it.wireName == value }
                ?: throw IllegalArgumentException("Unknown TriggerType: '$value'")
    }
}

enum class AckMode(val wireName: String, val labelZh: String) {
    NOTIFY("notify", "仅通知"),
    CONFIRM("confirm", "需确认"),
    ALARM("alarm", "强提醒"),
    ;

    companion object {
        fun fromWireName(value: String): AckMode =
            entries.firstOrNull { it.wireName == value }
                ?: throw IllegalArgumentException("Unknown AckMode: '$value'")
    }
}

enum class CalendarMode(val wireName: String, val labelZh: String) {
    OFF("off", "关闭"),
    DISPLAY("display", "仅日历显示"),
    REMIND("remind", "由日历提醒"),
    ;

    companion object {
        fun fromWireName(value: String): CalendarMode =
            entries.firstOrNull { it.wireName == value }
                ?: throw IllegalArgumentException("Unknown CalendarMode: '$value'")
    }
}

enum class OccurrenceState(val wireName: String, val labelZh: String) {
    PENDING("pending", "待触发"),
    FIRED("fired", "已提醒"),
    SNOOZED("snoozed", "已稍后"),
    DONE("done", "已完成"),
    SKIPPED("skipped", "已跳过"),
    MISSED("missed", "已错过"),
    ;

    val isTerminal: Boolean
        get() = this == DONE || this == SKIPPED || this == MISSED

    companion object {
        fun fromWireName(value: String): OccurrenceState =
            entries.firstOrNull { it.wireName == value }
                ?: throw IllegalArgumentException("Unknown OccurrenceState: '$value'")
    }
}

enum class ActionLogType(val wireName: String) {
    DONE("done"),
    SKIP("skip"),
    SNOOZE("snooze"),
    START_TIMER("start_timer"),
    FIRE("fire"),
    MISS("miss"),
    REOPEN("reopen"),
    ;

    companion object {
        fun fromWireName(value: String): ActionLogType =
            entries.firstOrNull { it.wireName == value }
                ?: throw IllegalArgumentException("Unknown ActionLogType: '$value'")
    }
}

@Serializable
data class NagPolicy(
    val intervalMinutes: Int = DEFAULT_INTERVAL_MINUTES,
    val maxCount: Int = DEFAULT_MAX_COUNT,
    val graceMinutes: Int = DEFAULT_GRACE_MINUTES,
) {
    val safeIntervalMinutes: Int
        get() = intervalMinutes.coerceAtLeast(1)

    val safeMaxCount: Int
        get() = maxCount.coerceAtLeast(0)

    val safeGraceMinutes: Int
        get() = graceMinutes.coerceAtLeast(0)

    companion object {
        const val DEFAULT_INTERVAL_MINUTES = 10
        const val DEFAULT_MAX_COUNT = 6
        const val DEFAULT_GRACE_MINUTES = 120
        val DEFAULT = NagPolicy()
    }
}

@Serializable
data class SubtaskItem(
    val id: String,
    val title: String,
    val done: Boolean = false,
    val sortOrder: Int = 0,
)

data class Task(
    val id: String,
    val title: String,
    val notes: String = "",
    val triggerType: TriggerType,
    val rrule: String? = null,
    val intervalDays: Int? = null,
    val timerMinutes: Int? = null,
    val dueAtMs: Long? = null,
    val timeOfDayMinutes: Int? = null,
    val timezone: String = "Asia/Shanghai",
    val leadReminders: List<Int> = emptyList(),
    val lunarMonth: Int? = null,
    val lunarDay: Int? = null,
    val lunarIsLeap: Boolean = false,
    val ackMode: AckMode = AckMode.NOTIFY,
    val nagPolicy: NagPolicy = NagPolicy.DEFAULT,
    val calendarMode: CalendarMode = CalendarMode.DISPLAY,
    val subtasks: List<SubtaskItem> = emptyList(),
    val archived: Boolean = false,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val hlc: String = "",
    val deleted: Boolean = false,
    val localSeq: Long = 0L,
)

data class Occurrence(
    val id: String,
    val taskId: String,
    val scheduledAtMs: Long?,
    val state: OccurrenceState = OccurrenceState.PENDING,
    val snoozeUntilMs: Long? = null,
    val nagCount: Int = 0,
    val firedLeadMinutes: List<Int> = emptyList(),
    val nextFireAtMs: Long? = null,
    val lastFiredAtMs: Long? = null,
    val completedAtMs: Long? = null,
    val updatedAtMs: Long = 0L,
    val hlc: String = "",
    val deleted: Boolean = false,
    val localSeq: Long = 0L,
)

data class ActionLog(
    val id: String,
    val occurrenceId: String,
    val taskId: String,
    val action: ActionLogType,
    val deviceId: String,
    val atMs: Long,
    val payloadJson: String? = null,
    val localSeq: Long = 0L,
)

data class Tag(
    val id: String,
    val name: String,
    val colorHex: String,
    val hlc: String = "",
    val deleted: Boolean = false,
    val localSeq: Long = 0L,
)

data class OccurrenceWithTask(
    val occurrence: Occurrence,
    val task: Task,
    val tags: List<Tag> = emptyList(),
)

data class TaskWithDetails(
    val task: Task,
    val tags: List<Tag> = emptyList(),
    val nextOccurrence: Occurrence? = null,
    val activeOccurrenceCount: Int = 0,
    val overdueCount: Int = 0,
)

data class DefaultReminderSettings(
    val defaultAckMode: AckMode = AckMode.NOTIFY,
    val defaultNagIntervalMinutes: Int = NagPolicy.DEFAULT_INTERVAL_MINUTES,
    val defaultNagMaxCount: Int = NagPolicy.DEFAULT_MAX_COUNT,
    val defaultCalendarMode: CalendarMode = CalendarMode.DISPLAY,
) {
    fun toNagPolicy(): NagPolicy = NagPolicy(
        intervalMinutes = defaultNagIntervalMinutes.coerceAtLeast(1),
        maxCount = defaultNagMaxCount.coerceAtLeast(0),
        graceMinutes = NagPolicy.DEFAULT_GRACE_MINUTES,
    )
}

object TodoJson {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    fun encodeNagPolicy(policy: NagPolicy): String = json.encodeToString(policy)

    fun decodeNagPolicy(raw: String?): NagPolicy {
        if (raw.isNullOrBlank()) return NagPolicy.DEFAULT
        return runCatching { json.decodeFromString<NagPolicy>(raw) }.getOrDefault(NagPolicy.DEFAULT)
    }

    fun encodeSubtasks(subtasks: List<SubtaskItem>): String = json.encodeToString(subtasks)

    fun decodeSubtasks(raw: String?): List<SubtaskItem> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<SubtaskItem>>(raw) }.getOrDefault(emptyList())
    }

    fun encodeIntList(values: List<Int>): String = json.encodeToString(values)

    fun decodeIntList(raw: String?): List<Int> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<Int>>(raw) }.getOrDefault(emptyList())
    }
}
