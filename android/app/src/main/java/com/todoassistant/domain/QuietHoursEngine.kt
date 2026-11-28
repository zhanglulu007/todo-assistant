package com.todoassistant.domain

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

@Serializable
data class QuietHoursPolicy(
    val enabled: Boolean = false,
    val startMinutes: Int = DEFAULT_START_MINUTES,
    val endMinutes: Int = DEFAULT_END_MINUTES,
    val allowAlarmBypass: Boolean = true,
) {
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
 * Pure Kotlin deterministic engine for Quiet Hours (免打扰时段) and Daily Missed Summary Digest
 * (每日错过汇总) matching `spec/recurrence.md` §5 and `spec/vectors/dnd_summary_vectors.json`.
 */
object QuietHoursEngine {

    fun isInQuietHours(
        nowMs: Long,
        timezone: String,
        policy: QuietHoursPolicy,
    ): Boolean {
        if (!policy.enabled) return false
        val start = policy.startMinutes.coerceIn(0, 1439)
        val end = policy.endMinutes.coerceIn(0, 1439)
        if (start == end) return false

        val zone = RecurrenceEngine.safeZoneId(timezone)
        val zdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val minuteOfDay = zdt.hour * 60 + zdt.minute

        return if (start < end) {
            minuteOfDay in start until end
        } else {
            minuteOfDay >= start || minuteOfDay < end
        }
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
        if (!isInQuietHours(nowMs, timezone, policy)) return nowMs
        val start = policy.startMinutes.coerceIn(0, 1439)
        val end = policy.endMinutes.coerceIn(0, 1439)
        val zone = RecurrenceEngine.safeZoneId(timezone)
        val zdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val localDate = zdt.toLocalDate()
        val minuteOfDay = zdt.hour * 60 + zdt.minute

        val targetDate = when {
            start < end -> localDate
            minuteOfDay >= start -> localDate.plusDays(1)
            else -> localDate
        }
        return combineLocalDateMinutes(targetDate, end, zone)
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
