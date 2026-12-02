package com.todoassistant.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import com.todoassistant.data.TodoRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * T-A5 / R-05 & T-C1 / W-03:
 * Manages:
 * 1. Daily midnight maintenance alarm (local 00:00:30 via `setExactAndAllowWhileIdle`):
 *    expands the 60-day recurring window, unconditionally calls `syncAllAlarms`, refreshes widgets,
 *    and re-arms daily digest.
 * 2. Widget boundary refresh alarm (`setAndAllowWhileIdle`, non-exact):
 *    fires at the next due item / timer expiry / midnight so Glance widgets stay accurate even
 *    between user actions.
 */
@Singleton
class DailyMaintenanceScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val todoRepositoryProvider: Provider<TodoRepository>,
) {
    private val alarmManager = context.getSystemService(AlarmManager::class.java)

    fun scheduleNextMidnight(nowMs: Long = System.currentTimeMillis()): Long {
        val zone = ZoneId.systemDefault()
        val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val nextMidnight = ZonedDateTime.of(
            nowZdt.toLocalDate().plusDays(1),
            LocalTime.of(0, 0, 30),
            zone,
        ).toInstant().toEpochMilli()

        val pi = buildMaintenancePendingIntent(ACTION_DAILY_MAINTENANCE, REQUEST_CODE_MIDNIGHT)
        runCatching {
            if (alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextMidnight, pi)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextMidnight, pi)
            }
            Log.i(AlarmConstants.PROD_LOG_TAG, "DAILY_MAINTENANCE_SCHEDULED at=$nextMidnight")
        }.onFailure { err ->
            Log.e(AlarmConstants.PROD_LOG_TAG, "DAILY_MAINTENANCE_SCHEDULE_ERROR err=${err.message}", err)
        }
        return nextMidnight
    }

    suspend fun scheduleNextWidgetBoundary(nowMs: Long = System.currentTimeMillis()): Long? {
        val boundaryMs = runCatching {
            todoRepositoryProvider.get().computeNextWidgetBoundaryMs(nowMs, ZoneId.systemDefault())
        }.getOrNull() ?: return null

        val triggerAt = maxOf(boundaryMs, nowMs + 5_000L)
        val pi = buildMaintenancePendingIntent(ACTION_WIDGET_BOUNDARY, REQUEST_CODE_WIDGET_BOUNDARY)
        runCatching {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            Log.i(AlarmConstants.PROD_LOG_TAG, "WIDGET_BOUNDARY_SCHEDULED at=$triggerAt")
        }.onFailure { err ->
            Log.w(AlarmConstants.PROD_LOG_TAG, "WIDGET_BOUNDARY_SCHEDULE_ERROR err=${err.message}")
        }
        return triggerAt
    }

    private fun buildMaintenancePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, DailyMaintenanceReceiver::class.java).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val ACTION_DAILY_MAINTENANCE = "com.todoassistant.action.DAILY_MAINTENANCE"
        const val ACTION_WIDGET_BOUNDARY = "com.todoassistant.action.WIDGET_BOUNDARY_REFRESH"
        private const val REQUEST_CODE_MIDNIGHT = 900_050
        private const val REQUEST_CODE_WIDGET_BOUNDARY = 900_051
    }
}
