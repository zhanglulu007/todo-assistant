package com.todoassistant.domain.presentation

import kotlinx.serialization.Serializable

@Serializable
enum class PresentationKind {
    TIMER_OVERTIME,
    TIMER_RUNNING,
    ALARM_RINGING,
    NAGGING,
    DELIVERED,
    LEAD_WARNING,
    SNOOZED,
    OVERDUE,
    PAST_DUE_TODAY,
    MISSED,
    UPCOMING,
    DONE,
}

@Serializable
enum class PresentationAccent {
    DANGER,
    WARNING,
    ACCENT,
    AI,
    SUCCESS,
    NEUTRAL,
}

@Serializable
enum class PresentationIcon {
    ALARM,
    TIMER,
    CONFIRM,
    REMINDER,
    DEADLINE,
    SNOOZE,
    ALERT,
    DONE,
    NONE,
}

@Serializable
enum class PresentationActionKind {
    DONE,
    EXTEND_5M,
    EXTEND_10M,
    SNOOZE_10M,
    SNOOZE_1H,
    SNOOZE_TONIGHT,
    ACKNOWLEDGE,
    OPEN,
    RESCHEDULE,
    REOPEN,
}

@Serializable
data class PresentationAction(
    val kind: PresentationActionKind,
    val label: String,
    val isPrimary: Boolean = false,
)

@Serializable
data class ChronoSpec(
    val baseEpochMs: Long,
    val countDown: Boolean,
)

@Serializable
data class PresentationModel(
    val kind: PresentationKind,
    val title: String,
    val subtitle: String,
    val accent: PresentationAccent,
    val indicatorAccent: PresentationAccent = accent,
    val icon: PresentationIcon,
    val chronometer: ChronoSpec? = null,
    val progress: Float? = null,
    val actions: List<PresentationAction> = emptyList(),
    val isPriorDayDelivered: Boolean = false,
    val needsAttention: Boolean = false,
)
