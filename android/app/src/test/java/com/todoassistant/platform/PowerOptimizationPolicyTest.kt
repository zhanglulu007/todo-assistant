package com.todoassistant.platform

import com.todoassistant.reminder.TimerProgressScheduler
import com.todoassistant.reminder.notify.TimerNotifier
import com.todoassistant.sync.SyncWorker
import com.todoassistant.widget.TimerDialBitmapRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Plan 1 battery & wakeup optimizations (T1 / T3 / T4a / T5):
 * - Screen-aware countdown progress scheduling (zero minute RTC wakeups while screen is OFF)
 * - HyperOS Path A routine tick skip (zero 450ms XmsfFirewall blackouts per minute)
 * - SyncWorker periodic quiet-hours & screen-off idle gating
 * - TimerDialBitmapRenderer 1% progress quantization for LRU bitmap caching
 */
class PowerOptimizationPolicyTest {

    @Test
    fun `screen off suppresses minute wakeups and emits zero alarms for HyperOS Path A`() {
        val start = 1_000_000L
        val due = start + 30L * 60_000L
        val now = start + 5L * 60_000L

        val pathAOff = TimerProgressScheduler.computeNextSchedulePlan(
            isScreenInteractive = false,
            needsMinuteTickWhenInteractive = true,
            usesPathANativeChronometer = true,
            startedAtMs = start,
            dueAtMs = due,
            nowMs = now,
            isOvertime = false,
        )
        assertNull(pathAOff.triggerAtMs)
        assertFalse(pathAOff.preferExact)

        val pathBOff = TimerProgressScheduler.computeNextSchedulePlan(
            isScreenInteractive = false,
            needsMinuteTickWhenInteractive = true,
            usesPathANativeChronometer = false,
            startedAtMs = start,
            dueAtMs = due,
            nowMs = now,
            isOvertime = false,
        )
        // Next 10% step of 30m is at +6m (non-exact), NOT +1m exact.
        assertEquals(start + 6L * 60_000L, pathBOff.triggerAtMs)
        assertFalse(pathBOff.preferExact)

        val overtimeOff = TimerProgressScheduler.computeNextSchedulePlan(
            isScreenInteractive = false,
            needsMinuteTickWhenInteractive = true,
            usesPathANativeChronometer = false,
            startedAtMs = start,
            dueAtMs = due,
            nowMs = due + 2L * 60_000L,
            isOvertime = true,
        )
        assertNull(overtimeOff.triggerAtMs)
    }

    @Test
    fun `screen on schedules exact minute transitions for widgets and skips when Path A has no widgets`() {
        val start = 1_000_000L
        val due = start + 30L * 60_000L
        val now = start + 5L * 60_000L + 15_000L

        val withWidgets = TimerProgressScheduler.computeNextSchedulePlan(
            isScreenInteractive = true,
            needsMinuteTickWhenInteractive = true,
            usesPathANativeChronometer = true,
            startedAtMs = start,
            dueAtMs = due,
            nowMs = now,
            isOvertime = false,
        )
        assertNotNull(withWidgets.triggerAtMs)
        assertTrue(withWidgets.preferExact)
        assertEquals(now + 45_000L + 500L, withWidgets.triggerAtMs)

        val overtimeWithWidgets = TimerProgressScheduler.computeNextSchedulePlan(
            isScreenInteractive = true,
            needsMinuteTickWhenInteractive = true,
            usesPathANativeChronometer = false,
            startedAtMs = start,
            dueAtMs = due,
            nowMs = due + 65_000L,
            isOvertime = true,
        )
        assertNotNull(overtimeWithWidgets.triggerAtMs)
        assertTrue(overtimeWithWidgets.preferExact)

        val pathANoWidgets = TimerProgressScheduler.computeNextSchedulePlan(
            isScreenInteractive = true,
            needsMinuteTickWhenInteractive = false,
            usesPathANativeChronometer = true,
            startedAtMs = start,
            dueAtMs = due,
            nowMs = now,
            isOvertime = false,
        )
        assertNull(pathANoWidgets.triggerAtMs)
    }

    @Test
    fun `Path A repost is skipped only for unchanged routine progress ticks while running`() {
        val sig1 = TimerNotifier.buildPathASignature(
            notifId = 1001,
            occurrenceId = "occ-1",
            title = "洗衣服",
            dueAtMs = 2_000_000L,
            isOvertime = false,
            privacyMode = "public",
            liveDisplayMode = "coexist",
            totalActiveCount = 1,
            shouldAlert = false,
        )
        assertTrue(
            TimerNotifier.shouldSkipPathARepost(
                isProgressTick = true,
                shouldAlert = false,
                isOvertime = false,
                previousSignature = sig1,
                currentSignature = sig1,
                isCurrentlyPosted = true,
            ),
        )
        // Start / extend / manual sync always posts
        assertFalse(
            TimerNotifier.shouldSkipPathARepost(
                isProgressTick = false,
                shouldAlert = false,
                isOvertime = false,
                previousSignature = sig1,
                currentSignature = sig1,
                isCurrentlyPosted = true,
            ),
        )
        // Extended due time produces a new signature -> always posts
        val extendedSig = TimerNotifier.buildPathASignature(
            notifId = 1001,
            occurrenceId = "occ-1",
            title = "洗衣服",
            dueAtMs = 2_600_000L,
            isOvertime = false,
            privacyMode = "public",
            liveDisplayMode = "coexist",
            totalActiveCount = 1,
            shouldAlert = false,
        )
        assertFalse(
            TimerNotifier.shouldSkipPathARepost(
                isProgressTick = true,
                shouldAlert = false,
                isOvertime = false,
                previousSignature = sig1,
                currentSignature = extendedSig,
                isCurrentlyPosted = true,
            ),
        )
        // Overtime or dismissed notification -> always posts
        assertFalse(
            TimerNotifier.shouldSkipPathARepost(
                isProgressTick = true,
                shouldAlert = false,
                isOvertime = true,
                previousSignature = sig1,
                currentSignature = sig1,
                isCurrentlyPosted = true,
            ),
        )
        assertFalse(
            TimerNotifier.shouldSkipPathARepost(
                isProgressTick = true,
                shouldAlert = false,
                isOvertime = false,
                previousSignature = sig1,
                currentSignature = sig1,
                isCurrentlyPosted = false,
            ),
        )
    }

    @Test
    fun `SyncWorker skips only periodic sync during quiet hours or deep screen-off idle`() {
        assertEquals(
            "quiet_hours",
            SyncWorker.evaluatePeriodicSkipCause(
                reason = "periodic_60m",
                isInQuietHours = true,
                isScreenInteractive = true,
                screenOffDurationMs = 0L,
            ),
        )
        assertEquals(
            "screen_off_idle",
            SyncWorker.evaluatePeriodicSkipCause(
                reason = "periodic_60m",
                isInQuietHours = false,
                isScreenInteractive = false,
                screenOffDurationMs = SyncWorker.SCREEN_OFF_IDLE_SKIP_MS,
            ),
        )
        // Screen off for only 15m -> still allowed
        assertNull(
            SyncWorker.evaluatePeriodicSkipCause(
                reason = "periodic_60m",
                isInQuietHours = false,
                isScreenInteractive = false,
                screenOffDurationMs = 15L * 60_000L,
            ),
        )
        // Screen on outside quiet hours -> allowed
        assertNull(
            SyncWorker.evaluatePeriodicSkipCause(
                reason = "periodic_60m",
                isInQuietHours = false,
                isScreenInteractive = true,
                screenOffDurationMs = 0L,
            ),
        )
        // Non-periodic syncs (local_change, foreground, network_change, boot) are never skipped
        assertNull(
            SyncWorker.evaluatePeriodicSkipCause(
                reason = "local_change",
                isInQuietHours = true,
                isScreenInteractive = false,
                screenOffDurationMs = 999L * 60_000L,
            ),
        )
        assertNull(
            SyncWorker.evaluatePeriodicSkipCause(
                reason = "boot_ACTION_BOOT_COMPLETED",
                isInQuietHours = true,
                isScreenInteractive = false,
                screenOffDurationMs = 999L * 60_000L,
            ),
        )
    }

    @Test
    fun `TimerDialBitmapRenderer quantizes progress fractions into bounded integer percentages`() {
        assertEquals(5, TimerDialBitmapRenderer.quantizeProgressPct(0.0f))
        assertEquals(5, TimerDialBitmapRenderer.quantizeProgressPct(0.03f))
        assertEquals(35, TimerDialBitmapRenderer.quantizeProgressPct(0.351f))
        assertEquals(75, TimerDialBitmapRenderer.quantizeProgressPct(0.754f))
        assertEquals(100, TimerDialBitmapRenderer.quantizeProgressPct(1.2f))
    }
}
