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
    val autoCompleted: Boolean = false,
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
                val remainingSnooze = occurrence.snoozeUntilMs?.takeIf { it > firedAtMs }
                val nextFire = listOfNotNull(remainingSnooze, nextUnfiredLeadTime, scheduledAtMs).min()

                val updated = occurrence.copy(
                    state = OccurrenceState.PENDING,
                    snoozeUntilMs = remainingSnooze,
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

            // R-01: Snoozed pre-due deadline lead firing before scheduledAtMs.
            val pendingSnooze = occurrence.snoozeUntilMs
            if (pendingSnooze != null && firedAtMs >= pendingSnooze) {
                val nextUnfiredLeadTime = allLeads
                    .filter { it !in alreadyFired }
                    .map { scheduledAtMs - it * 60_000L }
                    .filter { it > firedAtMs }
                    .minOrNull()
                val nextFire = nextUnfiredLeadTime ?: scheduledAtMs
                val updated = occurrence.copy(
                    state = OccurrenceState.PENDING,
                    snoozeUntilMs = null,
                    lastFiredAtMs = firedAtMs,
                    nextFireAtMs = nextFire,
                    updatedAtMs = firedAtMs,
                )
                return ReminderTransitionResult(
                    occurrence = updated,
                    shouldNotify = true,
                    actionLogType = ActionLogType.FIRE,
                    isLeadReminder = true,
                    firedLeadMinutes = null,
                )
            }

            // No lead reminder due yet (e.g., spurious early wake before scheduledAtMs).
            val nextLeadOrDue = RecurrenceEngine.computeInitialDeadlineNextFireAt(
                dueAtMs = scheduledAtMs,
                leadRemindersMinutes = allLeads,
                firedLeadMinutes = alreadyFired,
                nowMs = firedAtMs,
            )
            val remainingSnooze = pendingSnooze?.takeIf { it > firedAtMs }
            val nextFire = listOfNotNull(remainingSnooze, nextLeadOrDue, scheduledAtMs).min()
            return ReminderTransitionResult(
                occurrence = occurrence.copy(nextFireAtMs = nextFire, updatedAtMs = firedAtMs),
                shouldNotify = false,
                actionLogType = null,
            )
        }

        val newNagCount = occurrence.nagCount + 1

        if (task.ackMode == AckMode.NOTIFY) {
            // Decision D3: NOTIFY timer auto-completes on due so it doesn't linger as overtime.
            if (task.triggerType == TriggerType.TIMER) {
                val updated = occurrence.copy(
                    state = OccurrenceState.DONE,
                    nagCount = newNagCount,
                    lastFiredAtMs = firedAtMs,
                    completedAtMs = firedAtMs,
                    snoozeUntilMs = null,
                    nextFireAtMs = null,
                    updatedAtMs = firedAtMs,
                )
                return ReminderTransitionResult(
                    occurrence = updated,
                    shouldNotify = true,
                    actionLogType = ActionLogType.DONE,
                    autoCompleted = true,
                )
            }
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
    ): ReminderTransitionResult = onSnooze(
        occurrence = occurrence,
        task = null,
        snoozeUntilMs = snoozeUntilMs,
        atMs = atMs,
    )

    fun onSnooze(
        occurrence: Occurrence,
        task: Task?,
        snoozeUntilMs: Long,
        atMs: Long,
    ): ReminderTransitionResult {
        // R-02: Terminal DONE/SKIPPED cannot be mutated by snooze.
        if (occurrence.state == OccurrenceState.DONE || occurrence.state == OccurrenceState.SKIPPED) {
            return ReminderTransitionResult(
                occurrence = occurrence,
                shouldNotify = false,
                actionLogType = null,
            )
        }

        // R-01: Pre-due snooze on a DEADLINE task preserves PENDING state and remaining leads/due.
        val scheduledAtMs = occurrence.scheduledAtMs
        if (task != null &&
            task.triggerType == TriggerType.DEADLINE &&
            scheduledAtMs != null &&
            snoozeUntilMs < scheduledAtMs &&
            occurrence.state == OccurrenceState.PENDING
        ) {
            val allLeads = RecurrenceEngine.normalizeLeadReminders(task.leadReminders)
            val alreadyFired = occurrence.firedLeadMinutes.toSet()
            val nextLeadMs = allLeads
                .filter { it !in alreadyFired }
                .map { scheduledAtMs - it * 60_000L }
                .filter { it > atMs }
                .minOrNull()
            val nextFire = listOfNotNull(snoozeUntilMs, nextLeadMs, scheduledAtMs).min()
            val updated = occurrence.copy(
                state = OccurrenceState.PENDING,
                snoozeUntilMs = snoozeUntilMs,
                nextFireAtMs = nextFire,
                completedAtMs = null,
                updatedAtMs = atMs,
            )
            return ReminderTransitionResult(
                occurrence = updated,
                shouldNotify = false,
                actionLogType = ActionLogType.SNOOZE,
            )
        }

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
        // R-02: Terminal DONE/SKIPPED cannot be re-completed; MISSED -> DONE remains allowed.
        if (occurrence.state == OccurrenceState.DONE || occurrence.state == OccurrenceState.SKIPPED) {
            return ReminderTransitionResult(
                occurrence = occurrence,
                shouldNotify = false,
                actionLogType = null,
            )
        }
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
        // R-02: Terminal DONE/SKIPPED cannot be re-skipped; MISSED -> SKIPPED remains allowed.
        if (occurrence.state == OccurrenceState.DONE || occurrence.state == OccurrenceState.SKIPPED) {
            return ReminderTransitionResult(
                occurrence = occurrence,
                shouldNotify = false,
                actionLogType = null,
            )
        }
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

    /**
     * Dynamic label matching [computeSnoozeTonightMs] so UI/Notification labels always agree with the target time.
     * N-21: During 00:00-04:59 displays "今天 20:00" instead of "今晚 20:00".
     */
    fun tonightSnoozeLabel(nowMs: Long, timezone: String): String {
        val zoneId = RecurrenceEngine.safeZoneId(timezone)
        val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zoneId)
        val earlyCutoff = ZonedDateTime.of(nowZdt.toLocalDate(), LocalTime.of(5, 0), zoneId)
        if (nowZdt.isBefore(earlyCutoff)) {
            return "今天 20:00"
        }
        val cutoff = ZonedDateTime.of(nowZdt.toLocalDate(), LocalTime.of(19, 30), zoneId)
        return if (nowZdt.isBefore(cutoff)) "今晚 20:00" else "明早 9:00"
    }

    /**
     * N-21: Preset "明早 / 明天 09:00" (`spec/recurrence.md` §3):
     * Before 05:00 local time (00:00-04:59), resolves to today 09:00; otherwise tomorrow 09:00.
     */
    fun computeSnoozeTomorrowMorningMs(nowMs: Long, timezone: String): Long {
        val zoneId = RecurrenceEngine.safeZoneId(timezone)
        val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zoneId)
        val today = nowZdt.toLocalDate()
        val earlyCutoff = ZonedDateTime.of(today, LocalTime.of(5, 0), zoneId)
        val targetDate = if (nowZdt.isBefore(earlyCutoff)) today else today.plusDays(1)
        return ZonedDateTime.of(targetDate, LocalTime.of(9, 0), zoneId).toInstant().toEpochMilli()
    }
}
