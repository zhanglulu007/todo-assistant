package com.todoassistant.reminder

import com.todoassistant.domain.AckMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies Decision D4 tiered alarm scheduling and 10% timer progress boundary calculation (T-B3 / T-B5).
 */
class AlarmTieredSchedulingTest {

    @Test
    fun `primary ALARM and CONFIRM initial triggers use setAlarmClock`() {
        assertTrue(
            OccurrenceAlarmScheduler.shouldUseAlarmClock(
                ackMode = AckMode.ALARM,
                isEarlyDeadlineLead = false,
                isBackup = false,
                nagCount = 0,
            ),
        )
        assertTrue(
            OccurrenceAlarmScheduler.shouldUseAlarmClock(
                ackMode = AckMode.CONFIRM,
                isEarlyDeadlineLead = false,
                isBackup = false,
                nagCount = 0,
            ),
        )
    }

    @Test
    fun `NOTIFY, early deadline leads, backups, and subsequent nag relays downgrade to setExactAndAllowWhileIdle`() {
        // NOTIFY never uses setAlarmClock
        assertFalse(
            OccurrenceAlarmScheduler.shouldUseAlarmClock(
                ackMode = AckMode.NOTIFY,
                isEarlyDeadlineLead = false,
                isBackup = false,
                nagCount = 0,
            ),
        )
        // Backup alarm never uses setAlarmClock even for ALARM
        assertFalse(
            OccurrenceAlarmScheduler.shouldUseAlarmClock(
                ackMode = AckMode.ALARM,
                isEarlyDeadlineLead = false,
                isBackup = true,
                nagCount = 0,
            ),
        )
        // Early deadline lead never uses setAlarmClock
        assertFalse(
            OccurrenceAlarmScheduler.shouldUseAlarmClock(
                ackMode = AckMode.ALARM,
                isEarlyDeadlineLead = true,
                isBackup = false,
                nagCount = 0,
            ),
        )
        // Subsequent nag relay (nagCount > 0) uses setExactAndAllowWhileIdle
        assertFalse(
            OccurrenceAlarmScheduler.shouldUseAlarmClock(
                ackMode = AckMode.ALARM,
                isEarlyDeadlineLead = false,
                isBackup = false,
                nagCount = 1,
            ),
        )
        assertFalse(
            OccurrenceAlarmScheduler.shouldUseAlarmClock(
                ackMode = AckMode.CONFIRM,
                isEarlyDeadlineLead = false,
                isBackup = false,
                nagCount = 2,
            ),
        )
    }

    @Test
    fun `computeNextTenPercentBoundaryMs advances in 10 percent steps and returns null near completion`() {
        val start = 1_000_000L
        val durationMs = 20 * 60_000L // 20 min -> 10% step = 2 min (120_000ms)
        val due = start + durationMs

        // At t = 0 -> next boundary is 10% (2 min)
        assertEquals(start + 120_000L, TimerProgressScheduler.computeNextTenPercentBoundaryMs(start, due, start))
        // At t = 2m30s -> next boundary is 20% (4 min)
        assertEquals(
            start + 240_000L,
            TimerProgressScheduler.computeNextTenPercentBoundaryMs(start, due, start + 150_000L),
        )
        // At t = 19m58s (within 5s of due) -> returns null so we don't schedule redundant tick
        assertNull(TimerProgressScheduler.computeNextTenPercentBoundaryMs(start, due, due - 2_000L))
        // Past due -> null
        assertNull(TimerProgressScheduler.computeNextTenPercentBoundaryMs(start, due, due + 10_000L))
    }

    @Test
    fun `short timer clamps step to minimum 30 seconds`() {
        val start = 1_000_000L
        val due = start + 120_000L // 2 min timer (10% would be 12s, clamped to 30s)
        val next = TimerProgressScheduler.computeNextTenPercentBoundaryMs(start, due, start)
        assertNotNull(next)
        assertEquals(start + 30_000L, next)
    }

    @Test
    fun `confirmNoAlarmClock downgrades CONFIRM while keeping ALARM on setAlarmClock (N2-14)`() {
        assertFalse(
            OccurrenceAlarmScheduler.shouldUseAlarmClock(
                ackMode = AckMode.CONFIRM,
                isEarlyDeadlineLead = false,
                isBackup = false,
                nagCount = 0,
                confirmNoAlarmClock = true,
            ),
        )
        assertTrue(
            OccurrenceAlarmScheduler.shouldUseAlarmClock(
                ackMode = AckMode.ALARM,
                isEarlyDeadlineLead = false,
                isBackup = false,
                nagCount = 0,
                confirmNoAlarmClock = true,
            ),
        )
    }

    @Test
    fun `computeNextMinuteTransitionMs applies overtime backoff cap (N2-12)`() {
        val due = 10_000_000L
        // 0..30 min overtime -> every 1 min
        val at5m = TimerProgressScheduler.computeNextMinuteTransitionMs(
            dueAtMs = due,
            nowMs = due + 5 * 60_000L + 10_000L,
            isOvertime = true,
        )
        assertEquals(due + 6 * 60_000L + 500L, at5m)

        // 30m..2h overtime -> every 5 min
        val at35m = TimerProgressScheduler.computeNextMinuteTransitionMs(
            dueAtMs = due,
            nowMs = due + 36 * 60_000L,
            isOvertime = true,
        )
        assertEquals(due + 40 * 60_000L + 500L, at35m)

        // >= 2h overtime -> stop background ticks (returns null)
        val at2h = TimerProgressScheduler.computeNextMinuteTransitionMs(
            dueAtMs = due,
            nowMs = due + 120 * 60_000L,
            isOvertime = true,
        )
        assertNull(at2h)
    }
}
