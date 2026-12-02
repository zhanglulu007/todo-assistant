package com.todoassistant.reminder

import com.todoassistant.widget.formatStaticWidgetTimerLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for P0/P1/P2 fixes discovered during real-device verification on Xiaomi 15 (HyperOS 4.0).
 */
class V11RegressionFixesTest {

    @Test
    fun peerFiredWindow_handlesClockSkewAndRejectsStale() {
        val now = 1_700_000_000_000L
        // PC clock 2 seconds ahead of phone (real-device measured skew ~1.7s)
        assertTrue(LocalFireAlertDispatcher.isRecentPeerFired(now + 2_000L, now))
        // PC clock 30 seconds ahead
        assertTrue(LocalFireAlertDispatcher.isRecentPeerFired(now + 30_000L, now))
        // PC fired 45 seconds ago
        assertTrue(LocalFireAlertDispatcher.isRecentPeerFired(now - 45_000L, now))
        // Stale fire from 10 minutes ago must not re-alert
        assertFalse(LocalFireAlertDispatcher.isRecentPeerFired(now - 600_000L, now))
        // Null timestamp
        assertFalse(LocalFireAlertDispatcher.isRecentPeerFired(null, now))
    }

    @Test
    fun dedupKey_matchesSameFireAndSeparatesDistinctNagsOrLeads() {
        val k1 = LocalFireAlertDispatcher.buildDedupKey("occ-1", 1, 100_000L, false, null)
        val k1Same = LocalFireAlertDispatcher.buildDedupKey("occ-1", 1, 100_000L, false, null)
        val k2 = LocalFireAlertDispatcher.buildDedupKey("occ-1", 2, 700_000L, false, null)
        val kLead = LocalFireAlertDispatcher.buildDedupKey("occ-1", 0, 100_000L, true, 120)

        assertEquals(k1, k1Same)
        assertNotEquals(k1, k2)
        assertNotEquals(k1, kLead)
    }

    @Test
    fun staticWidgetTimerLabel_formatsCountdownAndOvertimeCleanly() {
        val now = 1_700_000_000_000L
        // 14m 42s remaining -> rounds up to 15 minutes
        assertEquals(
            "剩 15 分钟",
            formatStaticWidgetTimerLabel(dueMs = now + 14 * 60_000L + 42_000L, nowMs = now, isCountDown = true, large = true),
        )
        assertEquals(
            "剩 15分",
            formatStaticWidgetTimerLabel(dueMs = now + 14 * 60_000L + 42_000L, nowMs = now, isCountDown = true, large = false),
        )
        // < 1 minute remaining
        assertEquals(
            "不足 1 分钟",
            formatStaticWidgetTimerLabel(dueMs = now + 45_000L, nowMs = now, isCountDown = true, large = true),
        )
        assertEquals(
            "<1分",
            formatStaticWidgetTimerLabel(dueMs = now + 45_000L, nowMs = now, isCountDown = true, large = false),
        )
        // > 1 hour remaining
        assertEquals(
            "剩 1 小时 30 分",
            formatStaticWidgetTimerLabel(dueMs = now + 90 * 60_000L, nowMs = now, isCountDown = true, large = true),
        )
        // Overtime 0..59s
        assertEquals(
            "刚刚到点",
            formatStaticWidgetTimerLabel(dueMs = now - 20_000L, nowMs = now, isCountDown = false, large = true),
        )
        // Overtime 3m 10s
        assertEquals(
            "已超时 3 分钟",
            formatStaticWidgetTimerLabel(dueMs = now - (3 * 60_000L + 10_000L), nowMs = now, isCountDown = false, large = true),
        )
    }

    @Test
    fun minuteTransitionScheduler_alignsToMinuteBoundaries() {
        val now = 1_700_000_000_000L
        // 14m 42s left -> next minute display rollover is 42s from now (+500ms buffer)
        val next = TimerProgressScheduler.computeNextMinuteTransitionMs(
            dueAtMs = now + 14 * 60_000L + 42_000L,
            nowMs = now,
            isOvertime = false,
        )
        assertNotNull(next)
        assertEquals(now + 42_500L, next)

        // <= 5s left -> returns null (let exact due alarm handle completion/overtime)
        assertNull(
            TimerProgressScheduler.computeNextMinuteTransitionMs(
                dueAtMs = now + 4_000L,
                nowMs = now,
                isOvertime = false,
            ),
        )

        // Overtime 20s -> next minute rollover at due + 60s + 500ms
        val due = now - 20_000L
        val nextOver = TimerProgressScheduler.computeNextMinuteTransitionMs(
            dueAtMs = due,
            nowMs = now,
            isOvertime = true,
        )
        assertEquals(due + 60_500L, nextOver)
    }
}
