package com.todoassistant.domain

object SpikeAlarmStatus {
    const val SCHEDULED = "scheduled"
    const val FIRED = "fired"
    const val DONE = "done"
    const val SNOOZED = "snoozed"
}

data class SpikeAlarmLog(
    val id: Long,
    val label: String,
    val createdAt: Long,
    val scheduledAt: Long,
    val firedAt: Long?,
    val delayMs: Long?,
    val status: String,
    val strongReminder: Boolean,
    val wasColdStart: Boolean?,
    val processAgeAtFireMs: Long?,
    val parentAlarmId: Long?,
    val updatedAt: Long,
)
