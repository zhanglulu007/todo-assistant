package com.todoassistant.ui.components

import com.todoassistant.domain.AckMode
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Tag
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.domain.presentation.PresentationModel
import com.todoassistant.domain.presentation.ReminderPresentation
import java.time.ZoneId

/**
 * T-A2: Shared visual row model consumed across Today, Plan (Upcoming / All / Completed),
 * TaskDetailSheet header, and TodayTasksWidget so status ring color, ack badge, recurrence badge,
 * tags, subtask progress, and trailing time text remain 100% consistent.
 */
data class TaskRowModel(
    val title: String,
    val indicatorAccent: PresentationAccent,
    val isDone: Boolean,
    val isSkipped: Boolean,
    val isStrongAlarm: Boolean,
    val ackBadgeText: String?,
    val ackBadgeAccent: PresentationAccent,
    val recurrenceBadgeText: String?,
    val statusSubtitle: String,
    val trailingTimeText: String?,
    val trailingAccent: PresentationAccent,
    val subtaskProgressText: String?,
    val tags: List<Tag>,
    val presentation: PresentationModel,
) {
    companion object {
        fun from(
            item: OccurrenceWithTask,
            nowMs: Long,
            zone: ZoneId = ZoneId.systemDefault(),
            timerStartedAtMs: Long? = null,
            presentationOverride: PresentationModel? = null,
        ): TaskRowModel = from(
            occurrence = item.occurrence,
            task = item.task,
            tags = item.tags,
            nowMs = nowMs,
            zone = zone,
            timerStartedAtMs = timerStartedAtMs,
            presentationOverride = presentationOverride,
        )

        fun from(
            occurrence: Occurrence,
            task: Task,
            tags: List<Tag>,
            nowMs: Long,
            zone: ZoneId = ZoneId.systemDefault(),
            timerStartedAtMs: Long? = null,
            presentationOverride: PresentationModel? = null,
        ): TaskRowModel {
            val presentation = presentationOverride ?: ReminderPresentation.of(
                occurrence = occurrence,
                task = task,
                nowMs = nowMs,
                zone = zone,
                timerStartedAtMs = timerStartedAtMs,
            )
            val isDone = occurrence.state == OccurrenceState.DONE
            val isSkipped = occurrence.state == OccurrenceState.SKIPPED
            val isStrongAlarm = task.ackMode == AckMode.ALARM

            val ackBadgeText = when {
                isDone || isSkipped -> null
                task.triggerType == TriggerType.INBOX -> null
                task.ackMode == AckMode.ALARM -> "⏰ 强提醒"
                task.ackMode == AckMode.CONFIRM -> "需确认"
                else -> null
            }
            val ackBadgeAccent = when (task.ackMode) {
                AckMode.ALARM -> PresentationAccent.DANGER
                AckMode.CONFIRM -> if (presentation.kind == PresentationKind.NAGGING) {
                    PresentationAccent.WARNING
                } else {
                    PresentationAccent.ACCENT
                }
                AckMode.NOTIFY -> PresentationAccent.NEUTRAL
            }

            val recurrenceBadgeText = when (task.triggerType) {
                TriggerType.ONCE, TriggerType.INBOX, TriggerType.TIMER -> null
                else -> TodoFormatting.formatTaskScheduleSummary(task)
            }

            val effectiveMs = occurrence.snoozeUntilMs ?: occurrence.scheduledAtMs
            val trailingTimeText = when (presentation.kind) {
                PresentationKind.TIMER_RUNNING -> effectiveMs?.let { due ->
                    val mins = (((due - nowMs).coerceAtLeast(0L) + 59_999L) / 60_000L).coerceAtLeast(1L)
                    "剩 ${mins} 分"
                }
                PresentationKind.TIMER_OVERTIME -> effectiveMs?.let { due ->
                    val mins = ((nowMs - due).coerceAtLeast(0L) / 60_000L)
                    if (mins <= 0L) "刚到点" else "超时 ${mins} 分"
                }
                PresentationKind.DONE -> occurrence.completedAtMs?.let { ReminderPresentation.formatTime(it, zone) }
                else -> effectiveMs?.let { ReminderPresentation.formatRelativeOrShortTime(it, nowMs, zone) }
            }

            val trailingAccent = when (presentation.kind) {
                PresentationKind.OVERDUE,
                PresentationKind.MISSED,
                PresentationKind.ALARM_RINGING,
                PresentationKind.TIMER_OVERTIME,
                -> PresentationAccent.DANGER

                PresentationKind.NAGGING,
                PresentationKind.SNOOZED,
                PresentationKind.TIMER_RUNNING,
                -> PresentationAccent.WARNING

                PresentationKind.DELIVERED,
                PresentationKind.DONE,
                -> PresentationAccent.NEUTRAL

                else -> if (isStrongAlarm) PresentationAccent.DANGER else PresentationAccent.NEUTRAL
            }

            val subtasks = task.subtasks
            val subtaskProgressText = if (subtasks.isNotEmpty()) {
                "${subtasks.count { it.done }}/${subtasks.size}"
            } else {
                null
            }

            return TaskRowModel(
                title = task.title,
                indicatorAccent = presentation.indicatorAccent,
                isDone = isDone,
                isSkipped = isSkipped,
                isStrongAlarm = isStrongAlarm,
                ackBadgeText = ackBadgeText,
                ackBadgeAccent = ackBadgeAccent,
                recurrenceBadgeText = recurrenceBadgeText,
                statusSubtitle = presentation.subtitle,
                trailingTimeText = trailingTimeText,
                trailingAccent = trailingAccent,
                subtaskProgressText = subtaskProgressText,
                tags = tags,
                presentation = presentation,
            )
        }
    }
}
