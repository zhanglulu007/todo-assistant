package com.todoassistant.domain

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

@Serializable
data class QuietHoursWindow(
    val startMinutes: Int,
    val endMinutes: Int,
) {
    val isValid: Boolean
        get() = startMinutes.coerceIn(0, 1439) != endMinutes.coerceIn(0, 1439)
}

@Serializable
data class QuietHoursPolicy(
    val enabled: Boolean = false,
    val startMinutes: Int = DEFAULT_START_MINUTES,
    val endMinutes: Int = DEFAULT_END_MINUTES,
    val allowAlarmBypass: Boolean = true,
    val extraWindows: List<QuietHoursWindow> = emptyList(),
) {
    fun allWindows(): List<QuietHoursWindow> = buildList {
        add(QuietHoursWindow(startMinutes.coerceIn(0, 1439), endMinutes.coerceIn(0, 1439)))
        extraWindows.forEach { w ->
            add(QuietHoursWindow(w.startMinutes.coerceIn(0, 1439), w.endMinutes.coerceIn(0, 1439)))
        }
    }

    companion object {
        const val DEFAULT_START_MINUTES = 1380 // 23:00
        const val DEFAULT_END_MINUTES = 420 // 07:00
        val DEFAULT = QuietHoursPolicy()
    }
}

@Serializable
data class MissedSummaryPolicy(
    val enabled: Boolean = true,
    val summaryTimeMinutes: Int = DEFAULT_SUMMARY_TIME_MINUTES,
) {
    companion object {
        const val DEFAULT_SUMMARY_TIME_MINUTES = 510 // 08:30
        val DEFAULT = MissedSummaryPolicy()
    }
}

/**
 * Pure Kotlin deterministic engine for Night Quiet Hours (夜间静默时段) and Daily Missed Summary Digest
 * (每日待办汇总) matching `spec/recurrence.md` §5 and `spec/vectors/dnd_summary_vectors.json`.
 */
object QuietHoursEngine {

    private fun isMinuteInWindow(minuteOfDay: Int, window: QuietHoursWindow): Boolean {
        val start = window.startMinutes.coerceIn(0, 1439)
        val end = window.endMinutes.coerceIn(0, 1439)
        if (start == end) return false
        return if (start < end) {
            minuteOfDay in start until end
        } else {
            minuteOfDay >= start || minuteOfDay < end
        }
    }

    private fun computeWindowEndMs(
        nowMs: Long,
        zone: ZoneId,
        window: QuietHoursWindow,
    ): Long? {
        val start = window.startMinutes.coerceIn(0, 1439)
        val end = window.endMinutes.coerceIn(0, 1439)
        if (start == end) return null
        val zdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val minuteOfDay = zdt.hour * 60 + zdt.minute
        if (!isMinuteInWindow(minuteOfDay, window)) return null

        val localDate = zdt.toLocalDate()
        val targetDate = when {
            start < end -> localDate
            minuteOfDay >= start -> localDate.plusDays(1)
            else -> localDate
        }
        return combineLocalDateMinutes(targetDate, end, zone)
    }

    fun isInQuietHours(
        nowMs: Long,
        timezone: String,
        policy: QuietHoursPolicy,
    ): Boolean {
        if (!policy.enabled) return false
        val zone = RecurrenceEngine.safeZoneId(timezone)
        val zdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val minuteOfDay = zdt.hour * 60 + zdt.minute
        return policy.allWindows().any { isMinuteInWindow(minuteOfDay, it) }
    }

    fun shouldSuppressNotification(
        nowMs: Long,
        timezone: String,
        ackMode: AckMode,
        isLeadReminder: Boolean,
        policy: QuietHoursPolicy,
    ): Boolean {
        if (!isInQuietHours(nowMs, timezone, policy)) return false
        if (ackMode == AckMode.ALARM && !isLeadReminder && policy.allowAlarmBypass) {
            return false
        }
        return true
    }

    fun computeQuietHoursEndMs(
        nowMs: Long,
        timezone: String,
        policy: QuietHoursPolicy,
    ): Long {
        if (!policy.enabled) return nowMs
        val zone = RecurrenceEngine.safeZoneId(timezone)
        val windows = policy.allWindows()
        var cursorMs = nowMs
        // Follow overlapping/chained windows up to windows.size + 1 hops to guarantee termination.
        repeat(windows.size + 1) {
            val matchingEnds = windows.mapNotNull { computeWindowEndMs(cursorMs, zone, it) }
            val maxEnd = matchingEnds.maxOrNull() ?: return cursorMs
            if (maxEnd <= cursorMs) return cursorMs
            cursorMs = maxEnd
        }
        return cursorMs
    }

    /**
     * Decision D5: When a CONFIRM/ALARM reminder fires while suppressed by Quiet Hours,
     * defer its subsequent nag alarm until Quiet Hours ends instead of waking the device overnight.
     */
    fun computeDeferredNextFireMs(
        firedAtMs: Long,
        normalNextFireMs: Long?,
        timezone: String,
        ackMode: AckMode,
        isLeadReminder: Boolean,
        policy: QuietHoursPolicy,
    ): Long? {
        if (normalNextFireMs == null) return null
        if (!shouldSuppressNotification(firedAtMs, timezone, ackMode, isLeadReminder, policy)) {
            return normalNextFireMs
        }
        val quietEndMs = computeQuietHoursEndMs(firedAtMs, timezone, policy)
        return maxOf(normalNextFireMs, quietEndMs)
    }

    fun formatLocalDateIso(
        epochMs: Long,
        timezone: String,
    ): String {
        val zone = RecurrenceEngine.safeZoneId(timezone)
        return Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate().toString()
    }

    fun isDigestDueNow(
        nowMs: Long,
        timezone: String,
        summaryTimeMinutes: Int,
        lastDigestDateIso: String?,
    ): Boolean {
        val zone = RecurrenceEngine.safeZoneId(timezone)
        val localDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val todayIso = localDate.toString()
        val todayTargetMs = combineLocalDateMinutes(localDate, summaryTimeMinutes, zone)
        return lastDigestDateIso != todayIso && nowMs >= todayTargetMs
    }

    fun computeNextDigestFireMs(
        nowMs: Long,
        timezone: String,
        summaryTimeMinutes: Int,
        lastDigestDateIso: String?,
    ): Long {
        val zone = RecurrenceEngine.safeZoneId(timezone)
        val localDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val todayIso = localDate.toString()
        val todayTargetMs = combineLocalDateMinutes(localDate, summaryTimeMinutes, zone)
        return if (lastDigestDateIso != todayIso && nowMs < todayTargetMs) {
            todayTargetMs
        } else {
            combineLocalDateMinutes(localDate.plusDays(1), summaryTimeMinutes, zone)
        }
    }

    fun combineLocalDateMinutes(
        date: LocalDate,
        minutesOfDay: Int,
        zoneId: ZoneId,
    ): Long {
        val clamped = minutesOfDay.coerceIn(0, 1439)
        return ZonedDateTime.of(
            date,
            LocalTime.of(clamped / 60, clamped % 60),
            zoneId,
        ).toInstant().toEpochMilli()
    }
}
