package com.todoassistant.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.QuietHoursEngine
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

data class MissedSummaryTriggerResult(
    val posted: Boolean,
    val itemCount: Int,
    val reason: String,
    val digestDateIso: String? = null,
)

/**
 * Schedules and executes the daily Missed Summary Digest per `spec/recurrence.md` §5.2.
 */
@Singleton
class MissedSummaryScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val todoRepository: TodoRepository,
    private val preferencesRepository: DevicePreferencesRepository,
) {
    private val alarmManager = context.getSystemService(AlarmManager::class.java)

    suspend fun scheduleNextDigest(nowMs: Long = System.currentTimeMillis()): Long? =
        withContext(Dispatchers.IO) {
            val policy = preferencesRepository.getMissedSummaryPolicy()
            if (!policy.enabled) {
                cancelDigestAlarm()
                Log.i(AlarmConstants.SUMMARY_LOG_TAG, "MISSED_SUMMARY_SCHEDULE_CANCELLED reason=disabled")
                return@withContext null
            }

            val zoneId = ZoneId.systemDefault().id
            val lastDigestIso = preferencesRepository.getLastDigestDateIso()
            val nextFireMs = QuietHoursEngine.computeNextDigestFireMs(
                nowMs = nowMs,
                timezone = zoneId,
                summaryTimeMinutes = policy.summaryTimeMinutes,
                lastDigestDateIso = lastDigestIso,
            )

            val pendingIntent = buildAlarmPendingIntent(
                flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ) ?: return@withContext null

            val canExact = alarmManager.canScheduleExactAlarms()
            runCatching {
                if (canExact) {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        nextFireMs,
                        pendingIntent,
                    )
                } else {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        nextFireMs,
                        pendingIntent,
                    )
                }
                Log.i(
                    AlarmConstants.SUMMARY_LOG_TAG,
                    "MISSED_SUMMARY_SCHEDULED fireAtMs=$nextFireMs exact=$canExact timeMin=${policy.summaryTimeMinutes} lastIso=$lastDigestIso",
                )
                nextFireMs
            }.onFailure { err ->
                Log.e(AlarmConstants.SUMMARY_LOG_TAG, "MISSED_SUMMARY_SCHEDULE_ERROR err=${err.message}", err)
            }.getOrNull()
        }

    fun cancelDigestAlarm() {
        val existing = buildAlarmPendingIntent(
            flags = PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        if (existing != null) {
            alarmManager.cancel(existing)
            existing.cancel()
        }
    }

    suspend fun triggerDigestNow(
        force: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): MissedSummaryTriggerResult = withContext(Dispatchers.IO) {
        val policy = preferencesRepository.getMissedSummaryPolicy()
        val zone = ZoneId.systemDefault()
        val todayIso = QuietHoursEngine.formatLocalDateIso(nowMs, zone.id)
        val lastDigestIso = preferencesRepository.getLastDigestDateIso()

        if (!force) {
            if (!policy.enabled) {
                return@withContext MissedSummaryTriggerResult(
                    posted = false,
                    itemCount = 0,
                    reason = "disabled",
                )
            }
            if (!QuietHoursEngine.isDigestDueNow(
                    nowMs = nowMs,
                    timezone = zone.id,
                    summaryTimeMinutes = policy.summaryTimeMinutes,
                    lastDigestDateIso = lastDigestIso,
                )
            ) {
                return@withContext MissedSummaryTriggerResult(
                    posted = false,
                    itemCount = 0,
                    reason = "not_due_or_already_sent",
                )
            }
        }

        val items = todoRepository.getMissedSummaryItems(nowMs = nowMs, zoneId = zone)
        if (items.isEmpty()) {
            Log.i(AlarmConstants.SUMMARY_LOG_TAG, "MISSED_SUMMARY_SKIPPED force=$force reason=no_items")
            scheduleNextDigest(nowMs)
            return@withContext MissedSummaryTriggerResult(
                posted = false,
                itemCount = 0,
                reason = "no_items",
            )
        }

        ReminderNotificationHelper.showMissedSummaryNotification(
            context = context.applicationContext,
            items = items,
            firedAtMs = nowMs,
        )
        preferencesRepository.setLastDigestDateIso(todayIso)
        scheduleNextDigest(nowMs)

        MissedSummaryTriggerResult(
            posted = true,
            itemCount = items.size,
            reason = if (force) "forced" else "scheduled",
            digestDateIso = todayIso,
        )
    }

    /**
     * Called on startup/boot: if today's digest window has already passed without sending, catch up,
     * and always ensure the next daily alarm is armed.
     */
    suspend fun checkAndScheduleOnStartup(nowMs: Long = System.currentTimeMillis()) {
        val policy = preferencesRepository.getMissedSummaryPolicy()
        if (!policy.enabled) {
            cancelDigestAlarm()
            return
        }
        val zoneId = ZoneId.systemDefault().id
        val lastIso = preferencesRepository.getLastDigestDateIso()
        if (QuietHoursEngine.isDigestDueNow(nowMs, zoneId, policy.summaryTimeMinutes, lastIso)) {
            triggerDigestNow(force = false, nowMs = nowMs)
        } else {
            scheduleNextDigest(nowMs)
        }
    }

    private fun buildAlarmPendingIntent(flags: Int): PendingIntent? {
        val intent = Intent(context, MissedSummaryReceiver::class.java).apply {
            action = AlarmConstants.ACTION_MISSED_SUMMARY_FIRE
        }
        return PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags)
    }

    companion object {
        private const val REQUEST_CODE = 900_001
    }
}
