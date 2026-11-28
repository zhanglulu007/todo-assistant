package com.todoassistant.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import com.todoassistant.domain.SpikeAlarmLog

@Entity(tableName = "spike_alarm_log")
data class SpikeAlarmLogEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val label: String,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    @ColumnInfo(name = "scheduled_at")
    val scheduledAt: Long,
    @ColumnInfo(name = "fired_at")
    val firedAt: Long? = null,
    @ColumnInfo(name = "delay_ms")
    val delayMs: Long? = null,
    val status: String,
    @ColumnInfo(name = "strong_reminder")
    val strongReminder: Boolean = false,
    @ColumnInfo(name = "was_cold_start")
    val wasColdStart: Boolean? = null,
    @ColumnInfo(name = "process_age_at_fire_ms")
    val processAgeAtFireMs: Long? = null,
    @ColumnInfo(name = "parent_alarm_id")
    val parentAlarmId: Long? = null,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
) {
    fun toDomain(): SpikeAlarmLog = SpikeAlarmLog(
        id = id,
        label = label,
        createdAt = createdAt,
        scheduledAt = scheduledAt,
        firedAt = firedAt,
        delayMs = delayMs,
        status = status,
        strongReminder = strongReminder,
        wasColdStart = wasColdStart,
        processAgeAtFireMs = processAgeAtFireMs,
        parentAlarmId = parentAlarmId,
        updatedAt = updatedAt,
    )
}
