package com.todoassistant.domain

import java.time.Instant
import java.time.ZoneId

/**
 * Unified cross-platform classification of any occurrence for "Needs Attention / Overdue",
 * active timers, today pending, notified, done, and upcoming counts (v1.2 Decision D11).
 *
 * Shared golden test vectors: `spec/vectors/attention_vectors.json`.
 */
enum class AttentionClass(val wireName: String) {
    NEEDS_ATTENTION("needs_attention"),
    TIMER_RUNNING("timer_running"),
    TODAY_PENDING("today_pending"),
    NOTIFIED("notified"),
    DONE("done"),
    UPCOMING("upcoming"),
    ;

    companion object {
        fun fromWireName(value: String): AttentionClass =
            entries.firstOrNull { it.wireName.equals(value.trim(), ignoreCase = true) }
                ?: error("Unknown AttentionClass: $value")
    }
}

data class AttentionCounts(
    val needsAttention: Int = 0,
    val overtimeTimers: Int = 0,
    val timerRunning: Int = 0,
    val todayPending: Int = 0,
    val todayNotified: Int = 0,
    val inboxPending: Int = 0,
) {
    val activeTimersTotal: Int
        get() = timerRunning + overtimeTimers

    val nonTimerNeedsAttention: Int
        get() = (needsAttention - overtimeTimers).coerceAtLeast(0)

    /** Total actionable items for Today (needs attention + today's remaining scheduled tasks). */
    val todayActionableTotal: Int
        get() = needsAttention + todayPending
}

object AttentionRules {

    fun classify(
        occurrence: Occurrence,
        task: Task,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): AttentionClass {
        val localDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val startOfTodayMs = localDate.atStartOfDay(zone).toInstant().toEpochMilli()
        val endOfTodayMs = localDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        return classifyWithDayBounds(
            occurrence = occurrence,
            task = task,
            nowMs = nowMs,
            startOfTodayMs = startOfTodayMs,
            endOfTodayMs = endOfTodayMs,
        )
    }

    fun classifyWithDayBounds(
        occurrence: Occurrence,
        task: Task,
        nowMs: Long,
        startOfTodayMs: Long,
        endOfTodayMs: Long,
    ): AttentionClass {
        // 1. Terminal states
        if (occurrence.state == OccurrenceState.DONE || occurrence.state == OccurrenceState.SKIPPED) {
            return AttentionClass.DONE
        }

        // 2. Timers
        if (task.triggerType == TriggerType.TIMER) {
            if (task.ackMode == AckMode.NOTIFY && occurrence.state == OccurrenceState.FIRED) {
                return AttentionClass.NOTIFIED
            }
            val dueMs = occurrence.snoozeUntilMs ?: occurrence.scheduledAtMs
            val isOvertime = occurrence.state == OccurrenceState.FIRED ||
                occurrence.state == OccurrenceState.MISSED ||
                (dueMs != null && dueMs <= nowMs)
            return if (isOvertime) AttentionClass.NEEDS_ATTENTION else AttentionClass.TIMER_RUNNING
        }

        // 3. Undated inbox items
        if (task.triggerType == TriggerType.INBOX) {
            return AttentionClass.UPCOMING
        }

        val effectiveMs = occurrence.snoozeUntilMs ?: occurrence.scheduledAtMs

        // 4. MISSED always needs attention
        if (occurrence.state == OccurrenceState.MISSED) {
            return AttentionClass.NEEDS_ATTENTION
        }

        // 5. Decision D11: NOTIFY never counts toward overdue / needsAttention / badges / digest
        if (task.ackMode == AckMode.NOTIFY) {
            if (occurrence.state == OccurrenceState.FIRED) {
                return AttentionClass.NOTIFIED
            }
            if (effectiveMs != null && effectiveMs < startOfTodayMs) {
                return AttentionClass.NOTIFIED
            }
            return if (effectiveMs != null && effectiveMs < endOfTodayMs) {
                AttentionClass.TODAY_PENDING
            } else {
                AttentionClass.UPCOMING
            }
        }

        // 6. CONFIRM / ALARM
        if (occurrence.state == OccurrenceState.FIRED) {
            return AttentionClass.NEEDS_ATTENTION
        }
        if (occurrence.state == OccurrenceState.SNOOZED && effectiveMs != null && effectiveMs <= nowMs) {
            return AttentionClass.NEEDS_ATTENTION
        }
        if (effectiveMs != null && effectiveMs < startOfTodayMs) {
            return AttentionClass.NEEDS_ATTENTION
        }
        return if (effectiveMs != null && effectiveMs < endOfTodayMs) {
            AttentionClass.TODAY_PENDING
        } else {
            AttentionClass.UPCOMING
        }
    }

    fun isOvertimeTimer(
        occurrence: Occurrence,
        task: Task,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean = task.triggerType == TriggerType.TIMER &&
        classify(occurrence, task, nowMs, zone) == AttentionClass.NEEDS_ATTENTION

    fun summarize(
        items: Iterable<OccurrenceWithTask>,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): AttentionCounts {
        val localDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val startOfTodayMs = localDate.atStartOfDay(zone).toInstant().toEpochMilli()
        val endOfTodayMs = localDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

        var needsAttention = 0
        var overtimeTimers = 0
        var timerRunning = 0
        var todayPending = 0
        var todayNotified = 0
        var inboxPending = 0

        for (item in items) {
            val occ = item.occurrence
            val task = item.task
            if (occ.deleted || task.deleted || task.archived) continue
            if (task.triggerType == TriggerType.INBOX && !occ.state.isTerminal) {
                inboxPending++
                continue
            }
            when (classifyWithDayBounds(occ, task, nowMs, startOfTodayMs, endOfTodayMs)) {
                AttentionClass.NEEDS_ATTENTION -> {
                    needsAttention++
                    if (task.triggerType == TriggerType.TIMER) {
                        overtimeTimers++
                    }
                }

                AttentionClass.TIMER_RUNNING -> timerRunning++
                AttentionClass.TODAY_PENDING -> todayPending++
                AttentionClass.NOTIFIED -> {
                    val eff = occ.snoozeUntilMs ?: occ.scheduledAtMs
                    if (eff != null && eff in startOfTodayMs until endOfTodayMs) {
                        todayNotified++
                    }
                }

                AttentionClass.DONE, AttentionClass.UPCOMING -> Unit
            }
        }

        return AttentionCounts(
            needsAttention = needsAttention,
            overtimeTimers = overtimeTimers,
            timerRunning = timerRunning,
            todayPending = todayPending,
            todayNotified = todayNotified,
            inboxPending = inboxPending,
        )
    }
}
