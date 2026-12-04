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
import com.todoassistant.domain.SyncActionLogDto
import com.todoassistant.domain.SyncOccurrenceDto
import com.todoassistant.domain.SyncPeer
import com.todoassistant.domain.SyncTagDto
import com.todoassistant.domain.SyncTaskDto
import com.todoassistant.domain.SyncTaskTagDto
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

@Entity(
    tableName = "tasks",
    indices = [
        Index(value = ["local_seq"]),
    ],
)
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

    fun toSyncDto(): SyncTaskDto = SyncTaskDto(
        id = id,
        title = title,
        notes = notes,
        triggerType = triggerType,
        rrule = rrule,
        intervalDays = intervalDays,
        timerMinutes = timerMinutes,
        dueAtMs = dueAtMs,
        timeOfDayMinutes = timeOfDayMinutes,
        timezone = timezone,
        leadRemindersJson = leadRemindersJson,
        lunarMonth = lunarMonth,
        lunarDay = lunarDay,
        lunarIsLeap = lunarIsLeap,
        ackMode = ackMode,
        nagPolicyJson = nagPolicyJson,
        calendarMode = calendarMode,
        subtasksJson = subtasksJson,
        archived = archived,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
        hlc = hlc,
        deleted = deleted,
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

        fun fromSyncDto(dto: SyncTaskDto, localSeq: Long): TaskEntity = TaskEntity(
            id = dto.id,
            title = dto.title,
            notes = dto.notes,
            triggerType = dto.triggerType,
            rrule = dto.rrule,
            intervalDays = dto.intervalDays,
            timerMinutes = dto.timerMinutes,
            dueAtMs = dto.dueAtMs,
            timeOfDayMinutes = dto.timeOfDayMinutes,
            timezone = dto.timezone,
            leadRemindersJson = dto.leadRemindersJson,
            lunarMonth = dto.lunarMonth,
            lunarDay = dto.lunarDay,
            lunarIsLeap = dto.lunarIsLeap,
            ackMode = dto.ackMode,
            nagPolicyJson = dto.nagPolicyJson,
            calendarMode = dto.calendarMode,
            subtasksJson = dto.subtasksJson,
            archived = dto.archived,
            createdAtMs = dto.createdAtMs,
            updatedAtMs = dto.updatedAtMs,
            hlc = dto.hlc,
            deleted = dto.deleted,
            localSeq = localSeq,
        )
    }
}

@Entity(
    tableName = "occurrences",
    indices = [
        Index(value = ["task_id"]),
        Index(value = ["next_fire_at_ms"]),
        Index(value = ["state", "scheduled_at_ms"]),
        Index(value = ["local_seq"]),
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

    fun toSyncDto(): SyncOccurrenceDto = SyncOccurrenceDto(
        id = id,
        taskId = taskId,
        scheduledAtMs = scheduledAtMs,
        state = state,
        snoozeUntilMs = snoozeUntilMs,
        nagCount = nagCount,
        firedLeadIndicesJson = firedLeadIndicesJson,
        nextFireAtMs = nextFireAtMs,
        lastFiredAtMs = lastFiredAtMs,
        completedAtMs = completedAtMs,
        updatedAtMs = updatedAtMs,
        hlc = hlc,
        deleted = deleted,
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

        fun fromSyncDto(dto: SyncOccurrenceDto, localSeq: Long): OccurrenceEntity = OccurrenceEntity(
            id = dto.id,
            taskId = dto.taskId,
            scheduledAtMs = dto.scheduledAtMs,
            state = dto.state,
            snoozeUntilMs = dto.snoozeUntilMs,
            nagCount = dto.nagCount,
            firedLeadIndicesJson = dto.firedLeadIndicesJson,
            nextFireAtMs = dto.nextFireAtMs,
            lastFiredAtMs = dto.lastFiredAtMs,
            completedAtMs = dto.completedAtMs,
            updatedAtMs = dto.updatedAtMs,
            hlc = dto.hlc,
            deleted = dto.deleted,
            localSeq = localSeq,
        )
    }
}

@Entity(
    tableName = "action_logs",
    indices = [
        Index(value = ["occurrence_id"]),
        Index(value = ["local_seq"]),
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

    fun toSyncDto(): SyncActionLogDto = SyncActionLogDto(
        id = id,
        occurrenceId = occurrenceId,
        taskId = taskId,
        action = action,
        deviceId = deviceId,
        atMs = atMs,
        payloadJson = payloadJson,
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

        fun fromSyncDto(dto: SyncActionLogDto, localSeq: Long): ActionLogEntity = ActionLogEntity(
            id = dto.id,
            occurrenceId = dto.occurrenceId,
            taskId = dto.taskId,
            action = dto.action,
            deviceId = dto.deviceId,
            atMs = dto.atMs,
            payloadJson = dto.payloadJson,
            localSeq = localSeq,
        )
    }
}

@Entity(
    tableName = "tags",
    indices = [
        Index(value = ["local_seq"]),
    ],
)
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

    fun toSyncDto(): SyncTagDto = SyncTagDto(
        id = id,
        name = name,
        colorHex = colorHex,
        hlc = hlc,
        deleted = deleted,
    )

    companion object {
        fun fromSyncDto(dto: SyncTagDto, localSeq: Long): TagEntity = TagEntity(
            id = dto.id,
            name = dto.name,
            colorHex = dto.colorHex,
            hlc = dto.hlc,
            deleted = dto.deleted,
            localSeq = localSeq,
        )
    }
}

@Entity(
    tableName = "task_tags",
    primaryKeys = ["task_id", "tag_id"],
    indices = [
        Index(value = ["tag_id"]),
        Index(value = ["local_seq"]),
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
) {
    fun toSyncDto(): SyncTaskTagDto = SyncTaskTagDto(
        taskId = taskId,
        tagId = tagId,
        hlc = hlc,
        deleted = deleted,
    )

    companion object {
        fun fromSyncDto(dto: SyncTaskTagDto, localSeq: Long): TaskTagEntity = TaskTagEntity(
            taskId = dto.taskId,
            tagId = dto.tagId,
            hlc = dto.hlc,
            deleted = dto.deleted,
            localSeq = localSeq,
        )
    }
}

@Entity(tableName = "sync_peers")
data class SyncPeerEntity(
    @PrimaryKey
    @ColumnInfo(name = "server_device_id")
    val serverDeviceId: String,
    @ColumnInfo(name = "server_device_name")
    val serverDeviceName: String,
    @ColumnInfo(name = "encrypted_secret")
    val encryptedSecret: String,
    @ColumnInfo(name = "last_known_endpoint")
    val lastKnownEndpoint: String? = null,
    @ColumnInfo(name = "manual_endpoint")
    val manualEndpoint: String? = null,
    @ColumnInfo(name = "last_pulled_server_seq")
    val lastPulledServerSeq: Long = 0L,
    @ColumnInfo(name = "last_pushed_local_seq")
    val lastPushedLocalSeq: Long = 0L,
    @ColumnInfo(name = "last_sync_at_ms")
    val lastSyncAtMs: Long? = null,
    @ColumnInfo(name = "last_sync_status")
    val lastSyncStatus: String? = null,
    @ColumnInfo(name = "last_sync_error")
    val lastSyncError: String? = null,
    @ColumnInfo(name = "paired_at_ms")
    val pairedAtMs: Long,
) {
    fun toDomain(): SyncPeer = SyncPeer(
        serverDeviceId = serverDeviceId,
        serverDeviceName = serverDeviceName,
        lastKnownEndpoint = lastKnownEndpoint,
        manualEndpoint = manualEndpoint,
        lastPulledServerSeq = lastPulledServerSeq,
        lastPushedLocalSeq = lastPushedLocalSeq,
        lastSyncAtMs = lastSyncAtMs,
        lastSyncStatus = lastSyncStatus,
        lastSyncError = lastSyncError,
        pairedAtMs = pairedAtMs,
    )
}

@Entity(tableName = "calendar_event_mappings")
data class CalendarEventMappingEntity(
    @PrimaryKey
    @ColumnInfo(name = "occurrence_id")
    val occurrenceId: String,
    @ColumnInfo(name = "calendar_id")
    val calendarId: Long,
    @ColumnInfo(name = "calendar_event_id")
    val calendarEventId: Long,
    @ColumnInfo(name = "synced_hash")
    val syncedHash: String,
    @ColumnInfo(name = "calendar_mode")
    val calendarMode: String,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)

/**
 * Local-only marker table (NEVER synced) identifying temporary ad-hoc countdown timers
 * created via Quick Start or Quick Add timer mode (v1.1 Decision D6 / T-D3).
 * Once the occurrence finishes, the underlying task is soft-deleted (tombstone syncs to Windows).
 */
@Entity(tableName = "adhoc_timer_tasks")
data class AdhocTimerTaskEntity(
    @PrimaryKey
    @ColumnInfo(name = "task_id")
    val taskId: String,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
)

/**
 * Local-only visual/ordering metadata (NEVER synced) for timer templates:
 * emoji icon, manual drag sort order, and last-used timestamp for widget/tile defaults.
 */
@Entity(tableName = "timer_template_local_meta")
data class TimerTemplateLocalMetaEntity(
    @PrimaryKey
    @ColumnInfo(name = "task_id")
    val taskId: String,
    @ColumnInfo(name = "emoji")
    val emoji: String = "⏱",
    @ColumnInfo(name = "sort_order")
    val sortOrder: Int = 0,
    @ColumnInfo(name = "last_used_at_ms")
    val lastUsedAtMs: Long = 0L,
)

/**
 * Local-only log (NEVER synced) recording reminders silently delivered while Android system DND
 * is active, used to post the N13 DND Digest when system DND turns off (v1.2 Decision D14 / T-B3).
 */
@Entity(tableName = "dnd_silenced_log")
data class DndSilencedLogEntity(
    @PrimaryKey
    @ColumnInfo(name = "occurrence_id")
    val occurrenceId: String,
    @ColumnInfo(name = "task_id")
    val taskId: String,
    @ColumnInfo(name = "title")
    val title: String,
    @ColumnInfo(name = "ack_mode")
    val ackMode: String,
    @ColumnInfo(name = "silenced_at_ms")
    val silencedAtMs: Long,
    @ColumnInfo(name = "needs_confirmation")
    val needsConfirmation: Boolean,
)
