package com.todoassistant.reminder.notify

/**
 * Unified notification ID allocation and grouping constants (`01-系统集成界面设计.md` §3).
 * Reminders (N1-N5, N9) and individual Timer Live Updates (N6) each use `occurrenceNotificationId(occId)`.
 */
object NotificationIds {
    const val GROUP_REMINDERS = "todo_reminders"
    const val GROUP_ATTENTION = "todo_attention"

    const val DAILY_DIGEST = 900_001
    const val CATCHUP_DIGEST = 900_002
    const val DND_DIGEST = 900_003
    /** v1.2 T-B4: Single replaceable notification card for all NOTIFY / LEAD / quiet informational alerts. */
    const val NOTIFIED_DIGEST = 900_010
    const val GROUP_SUMMARY = 900_011
    const val RELIABILITY_STATUS = 900_020
    const val ALARM_RINGER_FGS = 900_030
    /** Companion promoted Live Update notification driving Super Island & AOD in coexist mode. */
    const val ALARM_LIVE_CAPSULE = 900_031
    const val TIMER_LIVE_FGS = 900_035
    /** Companion promoted Live Update notification driving status bar capsule & Super Island in coexist mode. */
    const val TIMER_LIVE_CAPSULE = 900_036
    const val TEST_REMINDER = 900_040

    fun occurrenceNotificationId(occurrenceId: String): Int =
        200_000 + (stableHashPositive(occurrenceId) % 500_000)

    fun stableHashPositive(input: String): Int {
        var hash = 0x811C9DC5.toInt()
        for (ch in input) {
            hash = hash xor ch.code
            hash *= 0x01000193
        }
        return hash and 0x7FFF_FFFF
    }
}
