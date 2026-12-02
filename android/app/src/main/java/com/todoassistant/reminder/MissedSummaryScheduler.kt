package com.todoassistant.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.QuietHoursEngine
import com.todoassistant.reminder.notify.DigestNotifier
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

data class MissedSummaryTriggerResult(
    val posted: Boolean,
    val itemCount: Int,
    val reason: String,
    val digestDateIso: String? = null,
    val missingNotificationPermission: Boolean = false,
)

/**
 * T-B1 / R-08 / S-03 / S-04: Schedules and executes the Daily Missed Summary Digest (N7).
 * - Guarded by [Mutex] to prevent duplicate boot-time posts (R-08).
 * - Defers summary schedule past Quiet Hours if summary time falls inside Quiet Hours (01 §3.7).
 * - Always re-arms the next alarm on every exit path (R-08).
 * - Test mode (`force = true`) checks notification permission (S-04) and NEVER mutates `lastDigestDateIso` (S-03).
 * - Auto-cancels the daily digest notification once all summarized items are resolved.
 */
@Singleton
class MissedSummaryScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val todoRepository: TodoRepository,
    private val preferencesRepository: DevicePreferencesRepository,
    private val digestNotifier: DigestNotifier,
) {
    private val alarmManager = context.getSystemService(AlarmManager::class.java)
    private val digestMutex = Mutex()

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
            val quietPolicy = preferencesRepository.getQuietHoursPolicy()
            var nextFireMs = QuietHoursEngine.computeNextDigestFireMs(
                nowMs = nowMs,
                timezone = zoneId,
                summaryTimeMinutes = policy.summaryTimeMinutes,
                lastDigestDateIso = lastDigestIso,
            )
            // 01 §3.7 / R-08: Defer past Quiet Hours if summary time overlaps Quiet Hours.
            if (QuietHoursEngine.isInQuietHours(nextFireMs, zoneId, quietPolicy)) {
                nextFireMs = QuietHoursEngine.computeQuietHoursEndMs(nextFireMs, zoneId, quietPolicy)
            }

            val pendingIntent = buildAlarmPendingIntent(
                flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ) ?: return@withContext null

            val canExact = alarmManager.canScheduleExactAlarms()
            runCatching {
                if (canExact) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextFireMs, pendingIntent)
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextFireMs, pendingIntent)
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
        digestMutex.withLock {
            val policy = preferencesRepository.getMissedSummaryPolicy()
            val zone = ZoneId.systemDefault()
            val todayIso = QuietHoursEngine.formatLocalDateIso(nowMs, zone.id)
            val lastDigestIso = preferencesRepository.getLastDigestDateIso()

            // S-04: Always check notification permission before claiming success.
            if (!digestNotifier.areNotificationsEnabled()) {
                if (!force) scheduleNextDigest(nowMs)
                return@withLock MissedSummaryTriggerResult(
                    posted = false,
                    itemCount = 0,
                    reason = "missing_notification_permission",
                    missingNotificationPermission = true,
                )
            }

            if (!force) {
                if (!policy.enabled) {
                    cancelDigestAlarm()
                    return@withLock MissedSummaryTriggerResult(
                        posted = false,
                        itemCount = 0,
                        reason = "disabled",
                    )
                }
                val quietPolicy = preferencesRepository.getQuietHoursPolicy()
                if (QuietHoursEngine.isInQuietHours(nowMs, zone.id, quietPolicy)) {
                    // Defer to end of quiet hours instead of posting now.
                    val deferredAt = QuietHoursEngine.computeQuietHoursEndMs(nowMs, zone.id, quietPolicy)
                    armSingleDeferredDigest(deferredAt)
                    return@withLock MissedSummaryTriggerResult(
                        posted = false,
                        itemCount = 0,
                        reason = "deferred_quiet_hours",
                    )
                }
                if (!QuietHoursEngine.isDigestDueNow(
                        nowMs = nowMs,
                        timezone = zone.id,
                        summaryTimeMinutes = policy.summaryTimeMinutes,
                        lastDigestDateIso = lastDigestIso,
                    )
                ) {
                    scheduleNextDigest(nowMs)
                    return@withLock MissedSummaryTriggerResult(
                        posted = false,
                        itemCount = 0,
                        reason = "not_due_or_already_sent",
                    )
                }
            }

            val items = todoRepository.getMissedSummaryItems(nowMs = nowMs, zoneId = zone)
            if (items.isEmpty()) {
                Log.i(AlarmConstants.SUMMARY_LOG_TAG, "MISSED_SUMMARY_SKIPPED force=$force reason=no_items")
                digestNotifier.cancelDailyDigest()
                if (!force) scheduleNextDigest(nowMs)
                return@withLock MissedSummaryTriggerResult(
                    posted = false,
                    itemCount = 0,
                    reason = "no_items",
                )
            }

            val posted = digestNotifier.showDailyDigest(items = items, firedAtMs = nowMs)
            // S-03: Test mode (force=true) MUST NOT overwrite lastDigestDateIso so today's real digest is preserved!
            if (posted && !force) {
                preferencesRepository.setLastDigestDateIso(todayIso)
            }
            if (!force) {
                scheduleNextDigest(nowMs)
            }

            MissedSummaryTriggerResult(
                posted = posted,
                itemCount = items.size,
                reason = if (force) "forced_test" else "scheduled",
                digestDateIso = if (!force && posted) todayIso else null,
            )
        }
    }

    /**
     * 01 §3.7: Automatically dismiss the daily digest notification once all summarized items are resolved.
     */
    suspend fun autoCancelDigestIfAllResolved(nowMs: Long = System.currentTimeMillis()) {
        runCatching {
            val remaining = todoRepository.getMissedSummaryItems(nowMs = nowMs, zoneId = ZoneId.systemDefault())
            if (remaining.isEmpty()) {
                digestNotifier.cancelDailyDigest()
            }
        }
    }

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

    private fun armSingleDeferredDigest(triggerAtMs: Long) {
        val pi = buildAlarmPendingIntent(PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE) ?: return
        runCatching {
            if (alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }
            Log.i(AlarmConstants.SUMMARY_LOG_TAG, "MISSED_SUMMARY_DEFERRED_QUIET until=$triggerAtMs")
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
