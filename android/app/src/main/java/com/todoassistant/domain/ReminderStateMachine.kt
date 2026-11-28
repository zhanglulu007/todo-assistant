package com.todoassistant.domain

import java.time.Instant
import java.time.LocalTime
import java.time.ZonedDateTime

data class ReminderTransitionResult(
    val occurrence: Occurrence,
    val shouldNotify: Boolean,
    val actionLogType: ActionLogType? = null,
    val isLeadReminder: Boolean = false,
    val firedLeadMinutes: Int? = null,
    val transitionedToMissed: Boolean = false,
)

/**
 * Pure Kotlin reminder state machine implementing `spec/data-model.md` §4 and `spec/recurrence.md` §3.
 */
object ReminderStateMachine {

    fun onFire(
        occurrence: Occurrence,
        task: Task,
        firedAtMs: Long,
    ): ReminderTransitionResult {
        if (occurrence.state.isTerminal) {
            return ReminderTransitionResult(
                occurrence = occurrence,
                shouldNotify = false,
                actionLogType = null,
            )
        }

        val scheduledAtMs = occurrence.scheduledAtMs

        // Deadline lead reminder check: firing before scheduledAtMs while pending.
        if (task.triggerType == TriggerType.DEADLINE &&
            scheduledAtMs != null &&
            firedAtMs < scheduledAtMs &&
            occurrence.state == OccurrenceState.PENDING
        ) {
            val allLeads = RecurrenceEngine.normalizeLeadReminders(task.leadReminders)
            val alreadyFired = occurrence.firedLeadMinutes.toSet()
            val newlyFired = allLeads.filter { minutes ->
                minutes !in alreadyFired && (scheduledAtMs - minutes * 60_000L) <= firedAtMs
            }

            if (newlyFired.isNotEmpty()) {
                val updatedFiredLeads = (alreadyFired + newlyFired).sortedDescending()
                val nextUnfiredLeadTime = allLeads
                    .filter { it !in updatedFiredLeads }
                    .map { scheduledAtMs - it * 60_000L }
                    .firstOrNull() // sorted descending by minutes -> ascending by fire time
                val nextFire = nextUnfiredLeadTime ?: scheduledAtMs

                val updated = occurrence.copy(
                    state = OccurrenceState.PENDING,
                    firedLeadMinutes = updatedFiredLeads,
                    lastFiredAtMs = firedAtMs,
                    nextFireAtMs = nextFire,
                    updatedAtMs = firedAtMs,
                )
                return ReminderTransitionResult(
                    occurrence = updated,
                    shouldNotify = true,
                    actionLogType = ActionLogType.FIRE,
                    isLeadReminder = true,
                    firedLeadMinutes = newlyFired.minOrNull(),
                )
            }

            // No lead reminder due yet (e.g., spurious early wake before scheduledAtMs).
            val nextFire = RecurrenceEngine.computeInitialDeadlineNextFireAt(
                dueAtMs = scheduledAtMs,
                leadRemindersMinutes = allLeads,
                firedLeadMinutes = alreadyFired,
                nowMs = firedAtMs,
            )
            return ReminderTransitionResult(
                occurrence = occurrence.copy(nextFireAtMs = nextFire, updatedAtMs = firedAtMs),
                shouldNotify = false,
                actionLogType = null,
            )
        }

        val newNagCount = occurrence.nagCount + 1

        if (task.ackMode == AckMode.NOTIFY) {
            val updated = occurrence.copy(
                state = OccurrenceState.FIRED,
                nagCount = newNagCount,
                lastFiredAtMs = firedAtMs,
                snoozeUntilMs = null,
                nextFireAtMs = null,
                updatedAtMs = firedAtMs,
            )
            return ReminderTransitionResult(
                occurrence = updated,
                shouldNotify = true,
                actionLogType = ActionLogType.FIRE,
            )
        }

        // CONFIRM or ALARM ack mode with NagPolicy.
        val policy = task.nagPolicy
        val intervalMs = policy.safeIntervalMinutes * 60_000L
        val maxCount = policy.safeMaxCount
        val graceMinutes = policy.safeGraceMinutes

        // Finite maxCount: once previous fires reached maxCount, the follow-up fire transitions to missed without notifying.
        if (maxCount > 0 && newNagCount > maxCount) {
            val updated = occurrence.copy(
                state = OccurrenceState.MISSED,
                nagCount = occurrence.nagCount,
                lastFiredAtMs = firedAtMs,
                snoozeUntilMs = null,
                nextFireAtMs = null,
                updatedAtMs = firedAtMs,
            )
            return ReminderTransitionResult(
                occurrence = updated,
                shouldNotify = false,
                actionLogType = ActionLogType.MISS,
                transitionedToMissed = true,
            )
        }

        // Unlimited maxCount (0): respect graceMinutes after scheduledAtMs if > 0.
        if (maxCount == 0 && graceMinutes > 0 && scheduledAtMs != null) {
            val graceDeadlineMs = scheduledAtMs + graceMinutes * 60_000L
            if (firedAtMs >= graceDeadlineMs) {
                val updated = occurrence.copy(
                    state = OccurrenceState.MISSED,
                    nagCount = occurrence.nagCount,
                    lastFiredAtMs = firedAtMs,
                    snoozeUntilMs = null,
                    nextFireAtMs = null,
                    updatedAtMs = firedAtMs,
                )
                return ReminderTransitionResult(
                    occurrence = updated,
                    shouldNotify = false,
                    actionLogType = ActionLogType.MISS,
                    transitionedToMissed = true,
                )
            }
        }

        // Fire reminder (either initial, intermediate nag, or final nag when newNagCount == maxCount)
        // and schedule next nag or miss-check deadline at firedAtMs + intervalMs.
        val updated = occurrence.copy(
            state = OccurrenceState.FIRED,
            nagCount = newNagCount,
            lastFiredAtMs = firedAtMs,
            snoozeUntilMs = null,
            nextFireAtMs = firedAtMs + intervalMs,
            updatedAtMs = firedAtMs,
        )
        return ReminderTransitionResult(
            occurrence = updated,
            shouldNotify = true,
            actionLogType = ActionLogType.FIRE,
        )
    }

    fun onSnooze(
        occurrence: Occurrence,
        snoozeUntilMs: Long,
        atMs: Long,
    ): ReminderTransitionResult {
        val updated = occurrence.copy(
            state = OccurrenceState.SNOOZED,
            snoozeUntilMs = snoozeUntilMs,
            nextFireAtMs = snoozeUntilMs,
            nagCount = 0,
            completedAtMs = null,
            updatedAtMs = atMs,
        )
        return ReminderTransitionResult(
            occurrence = updated,
            shouldNotify = false,
            actionLogType = ActionLogType.SNOOZE,
        )
    }

    fun onDone(
        occurrence: Occurrence,
        task: Task,
        completedAtMs: Long,
    ): ReminderTransitionResult {
        val updated = occurrence.copy(
            state = OccurrenceState.DONE,
            completedAtMs = completedAtMs,
            nextFireAtMs = null,
            snoozeUntilMs = null,
            updatedAtMs = completedAtMs,
        )
        return ReminderTransitionResult(
            occurrence = updated,
            shouldNotify = false,
            actionLogType = ActionLogType.DONE,
        )
    }

    fun onSkip(
        occurrence: Occurrence,
        task: Task,
        skippedAtMs: Long,
    ): ReminderTransitionResult {
        val updated = occurrence.copy(
            state = OccurrenceState.SKIPPED,
            completedAtMs = skippedAtMs,
            nextFireAtMs = null,
            snoozeUntilMs = null,
            updatedAtMs = skippedAtMs,
        )
        return ReminderTransitionResult(
            occurrence = updated,
            shouldNotify = false,
            actionLogType = ActionLogType.SKIP,
        )
    }

    fun onReopen(
        occurrence: Occurrence,
        task: Task,
        reopenedAtMs: Long,
    ): ReminderTransitionResult {
        val scheduledAtMs = occurrence.scheduledAtMs
        val nextFireAtMs = when {
            task.triggerType == TriggerType.INBOX || scheduledAtMs == null -> null
            scheduledAtMs <= reopenedAtMs -> null
            task.triggerType == TriggerType.DEADLINE -> RecurrenceEngine.computeInitialDeadlineNextFireAt(
                dueAtMs = scheduledAtMs,
                leadRemindersMinutes = task.leadReminders,
                firedLeadMinutes = occurrence.firedLeadMinutes.toSet(),
                nowMs = reopenedAtMs,
            )
            else -> scheduledAtMs
        }
        val updated = occurrence.copy(
            state = OccurrenceState.PENDING,
            completedAtMs = null,
            snoozeUntilMs = null,
            nagCount = 0,
            nextFireAtMs = nextFireAtMs,
            updatedAtMs = reopenedAtMs,
        )
        return ReminderTransitionResult(
            occurrence = updated,
            shouldNotify = false,
            actionLogType = ActionLogType.REOPEN,
        )
    }

    /**
     * Preset "今晚" snooze rule (`spec/recurrence.md` §3):
     * today 20:00 local time if `now < today 19:30`; otherwise tomorrow 09:00 local time.
     */
    fun computeSnoozeTonightMs(nowMs: Long, timezone: String): Long {
        val zoneId = RecurrenceEngine.safeZoneId(timezone)
        val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zoneId)
        val today = nowZdt.toLocalDate()
        val cutoff = ZonedDateTime.of(today, LocalTime.of(19, 30), zoneId)
        val target = if (nowZdt.isBefore(cutoff)) {
            ZonedDateTime.of(today, LocalTime.of(20, 0), zoneId)
        } else {
            ZonedDateTime.of(today.plusDays(1), LocalTime.of(9, 0), zoneId)
        }
        return target.toInstant().toEpochMilli()
    }
}
