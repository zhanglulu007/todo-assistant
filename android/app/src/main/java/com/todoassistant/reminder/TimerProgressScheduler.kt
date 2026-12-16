package com.todoassistant.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

data class TimerStepPlan(
    val triggerAtMs: Long?,
    val preferExact: Boolean,
)

/**
 * T-B3 / 01 §3.6: Replaces the 15-second Foreground Service ticker (`TimerLiveUpdateService`).
 * Schedules progress / minute ticks with screen-state awareness:
 * - Screen ON: schedules exact minute rollovers for widgets/capsules + 10% progress boundaries.
 * - Screen OFF: pauses 1-minute RTC wakeups (instant catch-up on ACTION_SCREEN_ON); uses non-exact
 *   10% boundary only when needed (and zero ticks for HyperOS Path A native HyperChronometer).
 */
@Singleton
class TimerProgressScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val alarmManager = context.getSystemService(AlarmManager::class.java)

    fun scheduleNextStep(nextStepAtMs: Long?, preferExact: Boolean = true) {
        if (nextStepAtMs == null) {
            cancel()
            return
        }
        val triggerAt = maxOf(nextStepAtMs, System.currentTimeMillis() + MIN_STEP_DELAY_MS)
        val pi = buildPendingIntent(PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE) ?: return
        runCatching {
            val useExact = preferExact && runCatching { alarmManager.canScheduleExactAlarms() }.getOrDefault(false)
            if (useExact) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
            Log.d(
                AlarmConstants.LIVE_TIMER_LOG_TAG,
                "TIMER_PROGRESS_STEP_SCHEDULED at=$triggerAt exact=$useExact preferExact=$preferExact",
            )
        }.onFailure { err ->
            Log.w(AlarmConstants.LIVE_TIMER_LOG_TAG, "TIMER_PROGRESS_STEP_ERROR err=${err.message}")
        }
    }

    fun cancel() {
        val existing = buildPendingIntent(PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        if (existing != null) {
            alarmManager.cancel(existing)
            existing.cancel()
        }
    }

    private fun buildPendingIntent(flags: Int): PendingIntent? {
        val intent = Intent(context, TimerProgressReceiver::class.java).apply {
            action = AlarmConstants.ACTION_TIMER_PROGRESS_TICK
        }
        return PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags)
    }

    companion object {
        private const val REQUEST_CODE = 900_105
        private const val MIN_STEP_DELAY_MS = 2_000L

        /**
         * Computes the screen-aware next progress step and whether it should request an exact alarm.
         *
         * - While screen is ON: schedules minute transitions when widgets or Path B capsules need them,
         *   plus 10% progress boundaries for Path B / custom notifications.
         * - While screen is OFF: suppresses 1-minute RTC wakeups completely (catching up immediately
         *   on `ACTION_SCREEN_ON`). For HyperOS Path A (`HyperChronometer` runs natively in SystemUI),
         *   returns no progress alarm at all (`null`). Otherwise schedules only non-exact 10% boundaries.
         */
        fun computeNextSchedulePlan(
            isScreenInteractive: Boolean,
            needsMinuteTickWhenInteractive: Boolean,
            usesPathANativeChronometer: Boolean,
            startedAtMs: Long,
            dueAtMs: Long,
            nowMs: Long,
            isOvertime: Boolean,
        ): TimerStepPlan {
            val tenPctStep = if (!isOvertime && !usesPathANativeChronometer) {
                computeNextTenPercentBoundaryMs(
                    startedAtMs = startedAtMs,
                    dueAtMs = dueAtMs,
                    nowMs = nowMs,
                )
            } else {
                null
            }

            if (!isScreenInteractive) {
                return TimerStepPlan(
                    triggerAtMs = tenPctStep,
                    preferExact = false,
                )
            }

            val minuteStep = if (needsMinuteTickWhenInteractive) {
                computeNextMinuteTransitionMs(
                    dueAtMs = dueAtMs,
                    nowMs = nowMs,
                    isOvertime = isOvertime,
                )
            } else {
                null
            }

            val earliest = listOfNotNull(tenPctStep, minuteStep).minOrNull()
            val preferExact = earliest != null && minuteStep != null && earliest == minuteStep
            return TimerStepPlan(triggerAtMs = earliest, preferExact = preferExact)
        }

        /**
         * Computes the next 10% progress boundary timestamp for a running countdown timer.
         */
        fun computeNextTenPercentBoundaryMs(
            startedAtMs: Long,
            dueAtMs: Long,
            nowMs: Long,
        ): Long? {
            if (dueAtMs <= nowMs) return null
            val totalMs = (dueAtMs - startedAtMs).coerceAtLeast(60_000L)
            val stepMs = (totalMs / 10L).coerceAtLeast(30_000L)
            val elapsedMs = (nowMs - startedAtMs).coerceAtLeast(0L)
            val nextBucket = (elapsedMs / stepMs) + 1L
            val nextAt = startedAtMs + nextBucket * stepMs
            return if (nextAt < dueAtMs - 5_000L) nextAt else null
        }

        /**
         * P0-2: Computes the next minute-display transition timestamp for HyperOS static-text
         * countdown widgets so `"剩 N 分钟"` steps cleanly on each minute rollover without
         * relying on HyperOS's broken RemoteViews Chronometer.
         */
        fun computeNextMinuteTransitionMs(
            dueAtMs: Long,
            nowMs: Long,
            isOvertime: Boolean,
        ): Long? {
            return if (!isOvertime) {
                val remainingMs = dueAtMs - nowMs
                if (remainingMs <= 5_000L) return null
                // Displayed minute count changes when remainingMs crosses a multiple of 60_000ms.
                val remMod = remainingMs % 60_000L
                val delayMs = if (remMod == 0L) 60_000L else remMod
                val nextAt = nowMs + delayMs + 500L
                if (nextAt < dueAtMs - 2_000L) nextAt else null
            } else {
                // v1.2 N2-12: Overtime backoff cap:
                // 0..30m -> every 1m; 30m..2h -> every 5m; >2h -> stop background ticks.
                val overtimeMs = (nowMs - dueAtMs).coerceAtLeast(0L)
                when {
                    overtimeMs >= OVERTIME_STOP_TICK_MS -> null
                    overtimeMs >= OVERTIME_FIVE_MIN_STEP_THRESHOLD_MS -> {
                        val nextBucket = (overtimeMs / FIVE_MIN_MS) + 1L
                        dueAtMs + nextBucket * FIVE_MIN_MS + 500L
                    }
                    else -> {
                        val nextMin = (overtimeMs / 60_000L) + 1L
                        dueAtMs + nextMin * 60_000L + 500L
                    }
                }
            }
        }

        private const val FIVE_MIN_MS = 5L * 60_000L
        private const val OVERTIME_FIVE_MIN_STEP_THRESHOLD_MS = 30L * 60_000L
        private const val OVERTIME_STOP_TICK_MS = 120L * 60_000L
    }
}
