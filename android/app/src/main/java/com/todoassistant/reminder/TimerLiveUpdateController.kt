package com.todoassistant.reminder

import com.todoassistant.reminder.notify.TimerNotifier
import javax.inject.Inject
import javax.inject.Singleton

data class TimerLiveUpdateStatus(
    val active: Boolean,
    val primaryOccurrenceId: String? = null,
    val primaryTitle: String? = null,
    val activeCount: Int = 0,
    val canPostPromoted: Boolean = false,
    val usedForegroundService: Boolean = false,
)

/**
 * Facade delegating live countdown timer notifications to [TimerNotifier]
 * (v1.1 T-B3: no Foreground Service, one Live Update notification per active timer).
 */
@Singleton
class TimerLiveUpdateController @Inject constructor(
    private val timerNotifier: TimerNotifier,
) {
    fun canPostPromotedNotifications(): Boolean = timerNotifier.canPostPromotedNotifications()

    suspend fun syncLiveTimerState(
        nowMs: Long = System.currentTimeMillis(),
        alertOccurrenceId: String? = null,
    ): TimerLiveUpdateStatus = timerNotifier.sync(
        nowMs = nowMs,
        alertOccurrenceId = alertOccurrenceId,
    )
}
