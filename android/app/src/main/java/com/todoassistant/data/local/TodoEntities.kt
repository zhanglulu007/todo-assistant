package com.todoassistant.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.ActionLog
import com.todoassistant.domain.ActionLogType
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.Tag
import com.todoassistant.domain.Task
import com.todoassistant.domain.TodoJson
import com.todoassistant.domain.TriggerType

@Entity(tableName = "meta")
data class MetaEntity(
    @PrimaryKey
    @ColumnInfo(name = "key")
    val key: String,
    @ColumnInfo(name = "value")
    val value: String,
) {
    companion object {
        const val KEY_LOCAL_SEQ = "local_seq"
        const val KEY_MAX_HLC = "max_hlc"
    }
}

@Entity(tableName = "tasks")
data class TaskEntity(
    @PrimaryKey
    val id: String,
    val title: String,
    val notes: String,
    @ColumnInfo(name = "trigger_type")
    val triggerType: String,
    val rrule: String?,
    @ColumnInfo(name = "interval_days")
    val intervalDays: Int?,
    @ColumnInfo(name = "timer_minutes")
    val timerMinutes: Int?,
    @ColumnInfo(name = "due_at_ms")
    val dueAtMs: Long?,
    @ColumnInfo(name = "time_of_day_minutes")
    val timeOfDayMinutes: Int?,
    val timezone: String,
    @ColumnInfo(name = "lead_reminders_json")
    val leadRemindersJson: String,
    @ColumnInfo(name = "lunar_month")
    val lunarMonth: Int?,
    @ColumnInfo(name = "lunar_day")
    val lunarDay: Int?,
    @ColumnInfo(name = "lunar_is_leap")
    val lunarIsLeap: Boolean,
    @ColumnInfo(name = "ack_mode")
    val ackMode: String,
    @ColumnInfo(name = "nag_policy_json")
    val nagPolicyJson: String,
    @ColumnInfo(name = "calendar_mode")
    val calendarMode: String,
    @ColumnInfo(name = "subtasks_json")
    val subtasksJson: String,
    val archived: Boolean,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
    val hlc: String,
    val deleted: Boolean,
    @ColumnInfo(name = "local_seq")
    val localSeq: Long,
) {
    fun toDomain(): Task = Task(
        id = id,
        title = title,
        notes = notes,
        triggerType = TriggerType.fromWireName(triggerType),
        rrule = rrule,
        intervalDays = intervalDays,
        timerMinutes = timerMinutes,
        dueAtMs = dueAtMs,
        timeOfDayMinutes = timeOfDayMinutes,
        timezone = timezone,
        leadReminders = TodoJson.decodeIntList(leadRemindersJson),
        lunarMonth = lunarMonth,
        lunarDay = lunarDay,
        lunarIsLeap = lunarIsLeap,
        ackMode = AckMode.fromWireName(ackMode),
        nagPolicy = TodoJson.decodeNagPolicy(nagPolicyJson),
        calendarMode = CalendarMode.fromWireName(calendarMode),
        subtasks = TodoJson.decodeSubtasks(subtasksJson),
        archived = archived,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
        hlc = hlc,
        deleted = deleted,
        localSeq = localSeq,
    )

    companion object {
        fun fromDomain(task: Task): TaskEntity = TaskEntity(
            id = task.id,
            title = task.title,
            notes = task.notes,
            triggerType = task.triggerType.wireName,
            rrule = task.rrule,
            intervalDays = task.intervalDays,
            timerMinutes = task.timerMinutes,
            dueAtMs = task.dueAtMs,
            timeOfDayMinutes = task.timeOfDayMinutes,
            timezone = task.timezone,
            leadRemindersJson = TodoJson.encodeIntList(task.leadReminders),
            lunarMonth = task.lunarMonth,
            lunarDay = task.lunarDay,
            lunarIsLeap = task.lunarIsLeap,
            ackMode = task.ackMode.wireName,
            nagPolicyJson = TodoJson.encodeNagPolicy(task.nagPolicy),
            calendarMode = task.calendarMode.wireName,
            subtasksJson = TodoJson.encodeSubtasks(task.subtasks),
            archived = task.archived,
            createdAtMs = task.createdAtMs,
            updatedAtMs = task.updatedAtMs,
            hlc = task.hlc,
            deleted = task.deleted,
            localSeq = task.localSeq,
        )
    }
}

@Entity(
    tableName = "occurrences",
    indices = [
        Index(value = ["task_id"]),
        Index(value = ["next_fire_at_ms"]),
        Index(value = ["state", "scheduled_at_ms"]),
    ],
)
data class OccurrenceEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo(name = "task_id")
    val taskId: String,
    @ColumnInfo(name = "scheduled_at_ms")
    val scheduledAtMs: Long?,
    val state: String,
    @ColumnInfo(name = "snooze_until_ms")
    val snoozeUntilMs: Long?,
    @ColumnInfo(name = "nag_count")
    val nagCount: Int,
    @ColumnInfo(name = "fired_lead_indices_json")
    val firedLeadIndicesJson: String,
    @ColumnInfo(name = "next_fire_at_ms")
    val nextFireAtMs: Long?,
    @ColumnInfo(name = "last_fired_at_ms")
    val lastFiredAtMs: Long?,
    @ColumnInfo(name = "completed_at_ms")
    val completedAtMs: Long?,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
    val hlc: String,
    val deleted: Boolean,
    @ColumnInfo(name = "local_seq")
    val localSeq: Long,
) {
    fun toDomain(): Occurrence = Occurrence(
        id = id,
        taskId = taskId,
        scheduledAtMs = scheduledAtMs,
        state = OccurrenceState.fromWireName(state),
        snoozeUntilMs = snoozeUntilMs,
        nagCount = nagCount,
        firedLeadMinutes = TodoJson.decodeIntList(firedLeadIndicesJson),
        nextFireAtMs = nextFireAtMs,
        lastFiredAtMs = lastFiredAtMs,
        completedAtMs = completedAtMs,
        updatedAtMs = updatedAtMs,
        hlc = hlc,
        deleted = deleted,
        localSeq = localSeq,
    )

    companion object {
        fun fromDomain(occurrence: Occurrence): OccurrenceEntity = OccurrenceEntity(
            id = occurrence.id,
            taskId = occurrence.taskId,
            scheduledAtMs = occurrence.scheduledAtMs,
            state = occurrence.state.wireName,
            snoozeUntilMs = occurrence.snoozeUntilMs,
            nagCount = occurrence.nagCount,
            firedLeadIndicesJson = TodoJson.encodeIntList(occurrence.firedLeadMinutes),
            nextFireAtMs = occurrence.nextFireAtMs,
            lastFiredAtMs = occurrence.lastFiredAtMs,
            completedAtMs = occurrence.completedAtMs,
            updatedAtMs = occurrence.updatedAtMs,
            hlc = occurrence.hlc,
            deleted = occurrence.deleted,
            localSeq = occurrence.localSeq,
        )
    }
}

@Entity(
    tableName = "action_logs",
    indices = [
        Index(value = ["occurrence_id"]),
    ],
)
data class ActionLogEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo(name = "occurrence_id")
    val occurrenceId: String,
    @ColumnInfo(name = "task_id")
    val taskId: String,
    val action: String,
    @ColumnInfo(name = "device_id")
    val deviceId: String,
    @ColumnInfo(name = "at_ms")
    val atMs: Long,
    @ColumnInfo(name = "payload_json")
    val payloadJson: String?,
    @ColumnInfo(name = "local_seq")
    val localSeq: Long,
) {
    fun toDomain(): ActionLog = ActionLog(
        id = id,
        occurrenceId = occurrenceId,
        taskId = taskId,
        action = ActionLogType.fromWireName(action),
        deviceId = deviceId,
        atMs = atMs,
        payloadJson = payloadJson,
        localSeq = localSeq,
    )

    companion object {
        fun fromDomain(log: ActionLog): ActionLogEntity = ActionLogEntity(
            id = log.id,
            occurrenceId = log.occurrenceId,
            taskId = log.taskId,
            action = log.action.wireName,
            deviceId = log.deviceId,
            atMs = log.atMs,
            payloadJson = log.payloadJson,
            localSeq = log.localSeq,
        )
    }
}

@Entity(tableName = "tags")
data class TagEntity(
    @PrimaryKey
    val id: String,
    val name: String,
    @ColumnInfo(name = "color_hex")
    val colorHex: String,
    val hlc: String,
    val deleted: Boolean,
    @ColumnInfo(name = "local_seq")
    val localSeq: Long,
) {
    fun toDomain(): Tag = Tag(
        id = id,
        name = name,
        colorHex = colorHex,
        hlc = hlc,
        deleted = deleted,
        localSeq = localSeq,
    )
}

@Entity(
    tableName = "task_tags",
    primaryKeys = ["task_id", "tag_id"],
    indices = [
        Index(value = ["tag_id"]),
    ],
)
data class TaskTagEntity(
    @ColumnInfo(name = "task_id")
    val taskId: String,
    @ColumnInfo(name = "tag_id")
    val tagId: String,
    val hlc: String,
    val deleted: Boolean,
    @ColumnInfo(name = "local_seq")
    val localSeq: Long,
)
