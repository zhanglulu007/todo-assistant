package com.todoassistant.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.todoassistant.MainActivity
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.local.OccurrenceDao
import com.todoassistant.data.local.TaskDao
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
import com.todoassistant.reminder.notify.DigestNotifier
import com.todoassistant.reminder.notify.NotificationIds
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Production alarm scheduler implementing v1.1 tiered scheduling (Decision D4 / T-B5)
 * and boot/freeze catch-up consolidation (N8 / R-10):
 * - Primary ALARM & primary CONFIRM main trigger -> `setAlarmClock` (highest reliability)
 * - NOTIFY, deadline lead warnings, ALL backup alarms, and subsequent nag relays -> `setExactAndAllowWhileIdle`
 * - If >= 3 overdue pending alarms accumulated after reboot/freeze, advance older ones in batch and
 *   post a single Catch-up Digest (N8) instead of storming notifications.
 */
@Singleton
class OccurrenceAlarmScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val occurrenceDao: OccurrenceDao,
    private val taskDao: TaskDao,
    private val digestNotifier: DigestNotifier,
    private val todoRepositoryProvider: Provider<TodoRepository>,
    private val preferencesRepositoryProvider: Provider<DevicePreferencesRepository>,
) {
    private val alarmManager = context.getSystemService(AlarmManager::class.java)

    suspend fun syncAllAlarms(nowMs: Long = System.currentTimeMillis()): Int = withContext(Dispatchers.IO) {
        val horizonMs = nowMs + SYNC_HORIZON_DAYS * DAY_MS
        val candidates = occurrenceDao.getSchedulableUpTo(horizonMs)
        if (candidates.isEmpty()) {
            Log.i(AlarmConstants.PROD_LOG_TAG, "SYNC_ALARMS count=0 horizonDays=$SYNC_HORIZON_DAYS")
            return@withContext 0
        }

        val taskMap = taskDao.getByIds(candidates.map { it.taskId }.distinct())
            .associate { it.id to it.toDomain() }

        val validPairs = candidates.mapNotNull { entity ->
            val occ = entity.toDomain()
            val task = taskMap[occ.taskId] ?: return@mapNotNull null
            if (task.deleted || task.archived || occ.nextFireAtMs == null) return@mapNotNull null
            OccurrenceWithTask(occurrence = occ, task = task)
        }

        // N8 / R-10: Detect catch-up storm (>= 3 overdue reminders older than 60s).
        val overdueStorm = validPairs.filter { item ->
            val nf = item.occurrence.nextFireAtMs ?: Long.MAX_VALUE
            nf < nowMs - CATCHUP_OVERDUE_THRESHOLD_MS && item.task.triggerType != TriggerType.TIMER
        }

        val suppressedByBatchIds = HashSet<String>()
        if (overdueStorm.size >= CATCHUP_BATCH_MIN_COUNT) {
            // Keep only the single latest ALARM or CONFIRM item to ring normally; batch the rest.
            val latestUrgent = overdueStorm
                .filter { it.task.ackMode == AckMode.ALARM || it.task.ackMode == AckMode.CONFIRM }
                .maxByOrNull { it.occurrence.nextFireAtMs ?: 0L }

            val toBatch = overdueStorm.filter { it.occurrence.id != latestUrgent?.occurrence?.id }
            val repo = todoRepositoryProvider.get()
            val quietPolicy = preferencesRepositoryProvider.get().getQuietHoursPolicy()
            val localTz = ZoneId.systemDefault().id

            for (item in toBatch) {
                suppressedByBatchIds.add(item.occurrence.id)
                runCatching {
                    val res = repo.processFire(
                        occurrenceId = item.occurrence.id,
                        firedAtMs = nowMs,
                        quietHoursPolicy = quietPolicy,
                        localTimezone = localTz,
                    )
                    if (res is com.todoassistant.data.FireProcessingResult.Handled &&
                        res.occurrence.nextFireAtMs != null
                    ) {
                        scheduleOccurrenceAlarms(res.occurrence, res.task)
                    } else {
                        cancelAlarmsOnly(item.occurrence.id)
                    }
                }
            }
            if (toBatch.isNotEmpty()) {
                digestNotifier.showCatchupSummary(toBatch, nowMs)
            }
        }

        var scheduled = 0
        for (item in validPairs) {
            val occ = item.occurrence
            if (occ.id in suppressedByBatchIds) continue
            val nextFire = occ.nextFireAtMs ?: continue
            val triggerAt = maxOf(nextFire, nowMs + MIN_OVERDUE_TRIGGER_DELAY_MS)
            runCatching {
                scheduleOccurrenceAlarms(occ, item.task, triggerAtOverrideMs = triggerAt)
                scheduled += 1
            }.onFailure { err ->
                Log.e(
                    AlarmConstants.PROD_LOG_TAG,
                    "SYNC_SCHEDULE_FAILED occId=${occ.id} err=${err.message}",
                    err,
                )
            }
        }
        Log.i(
            AlarmConstants.PROD_LOG_TAG,
            "SYNC_ALARMS totalCandidates=${validPairs.size} batched=${suppressedByBatchIds.size} scheduled=$scheduled",
        )
        scheduled
    }

    fun scheduleOccurrenceAlarms(
        occurrence: Occurrence,
        task: Task,
        triggerAtOverrideMs: Long? = null,
    ) {
        val nextFire = occurrence.nextFireAtMs ?: return
        val nowMs = System.currentTimeMillis()
        val primaryTriggerAt = triggerAtOverrideMs ?: maxOf(nextFire, nowMs + MIN_TRIGGER_DELAY_MS)

        val isEarlyDeadlineLead = task.triggerType == TriggerType.DEADLINE &&
            occurrence.scheduledAtMs != null &&
            nextFire < occurrence.scheduledAtMs

        val primaryIntent = requireNotNull(
            buildFirePendingIntent(
                occurrenceId = occurrence.id,
                isBackup = false,
                expectedFireAtMs = nextFire,
            ),
        )

        // Decision D4 + N2-14: Only primary (initial) ALARM / CONFIRM main triggers use setAlarmClock
        // (unless the user enabled confirmNoAlarmClock to avoid the status-bar alarm icon for CONFIRM).
        val confirmNoAlarmClock = preferencesRepositoryProvider.get().cachedConfirmNoAlarmClock
        val useAlarmClock = shouldUseAlarmClock(
            ackMode = task.ackMode,
            isEarlyDeadlineLead = isEarlyDeadlineLead,
            isBackup = false,
            nagCount = occurrence.nagCount,
            confirmNoAlarmClock = confirmNoAlarmClock,
        )
        if (useAlarmClock) {
            setAlarmClockSafe(primaryTriggerAt, primaryIntent, occurrence.id, isBackup = false)
        } else {
            setExactIdleSafe(primaryTriggerAt, primaryIntent, occurrence.id, isBackup = false)
        }

        // Pre-armed backup alarm for CONFIRM / ALARM main triggers (always setExactAndAllowWhileIdle per D4).
        val needsBackup = (task.ackMode == AckMode.CONFIRM || task.ackMode == AckMode.ALARM) &&
            !isEarlyDeadlineLead

        if (needsBackup) {
            val backupDelayMs = task.nagPolicy.safeIntervalMinutes * 60_000L
            val backupTriggerAt = primaryTriggerAt + backupDelayMs
            val backupIntent = requireNotNull(
                buildFirePendingIntent(
                    occurrenceId = occurrence.id,
                    isBackup = true,
                    expectedFireAtMs = nextFire,
                ),
            )
            setExactIdleSafe(backupTriggerAt, backupIntent, occurrence.id, isBackup = true)
        } else {
            cancelPendingIntent(occurrence.id, isBackup = true)
        }
    }

    fun cancelAlarmsOnly(occurrenceId: String) {
        cancelPendingIntent(occurrenceId, isBackup = false)
        cancelPendingIntent(occurrenceId, isBackup = true)
    }

    fun cancelAlarmsForOccurrence(occurrenceId: String) {
        cancelAlarmsOnly(occurrenceId)
        ReminderNotificationHelper.cancelOccurrenceNotification(context, occurrenceId)
        AlarmRingerService.dismissOccurrence(context, occurrenceId)
    }

    private fun setAlarmClockSafe(
        triggerAtMs: Long,
        operationIntent: PendingIntent,
        occurrenceId: String,
        isBackup: Boolean,
    ) {
        val showIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val info = AlarmManager.AlarmClockInfo(triggerAtMs, showIntent)
        runCatching {
            alarmManager.setAlarmClock(info, operationIntent)
            Log.i(
                AlarmConstants.PROD_LOG_TAG,
                "ALARM_ARMED api=setAlarmClock occId=$occurrenceId backup=$isBackup triggerAt=$triggerAtMs",
            )
        }.onFailure { err ->
            Log.e(
                AlarmConstants.PROD_LOG_TAG,
                "ALARM_ARM_FAILED api=setAlarmClock occId=$occurrenceId err=${err.message}",
                err,
            )
        }
    }

    private fun setExactIdleSafe(
        triggerAtMs: Long,
        operationIntent: PendingIntent,
        occurrenceId: String,
        isBackup: Boolean,
    ) {
        runCatching {
            if (alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, operationIntent)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, operationIntent)
            }
            Log.i(
                AlarmConstants.PROD_LOG_TAG,
                "ALARM_ARMED api=setExactAndAllowWhileIdle occId=$occurrenceId backup=$isBackup triggerAt=$triggerAtMs",
            )
        }.onFailure { err ->
            Log.e(
                AlarmConstants.PROD_LOG_TAG,
                "ALARM_ARM_FAILED api=setExactAndAllowWhileIdle occId=$occurrenceId err=${err.message}",
                err,
            )
        }
    }

    private fun cancelPendingIntent(occurrenceId: String, isBackup: Boolean) {
        val existing = buildFirePendingIntent(
            occurrenceId = occurrenceId,
            isBackup = isBackup,
            expectedFireAtMs = 0L,
            flags = PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        if (existing != null) {
            alarmManager.cancel(existing)
            existing.cancel()
        }
    }

    private fun buildFirePendingIntent(
        occurrenceId: String,
        isBackup: Boolean,
        expectedFireAtMs: Long,
        flags: Int = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    ): PendingIntent? {
        val role = if (isBackup) "backup" else "primary"
        val intent = Intent(context, OccurrenceAlarmReceiver::class.java).apply {
            action = AlarmConstants.ACTION_OCCURRENCE_FIRE
            data = Uri.parse("todoassistant://occ-alarm/$role/${Uri.encode(occurrenceId)}")
            putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occurrenceId)
            putExtra(AlarmConstants.EXTRA_IS_BACKUP, isBackup)
            putExtra(AlarmConstants.EXTRA_EXPECTED_FIRE_AT, expectedFireAtMs)
        }
        val requestCode = requestCodeFor(occurrenceId, isBackup)
        return PendingIntent.getBroadcast(context, requestCode, intent, flags)
    }

    companion object {
        private const val DAY_MS = 86_400_000L
        private const val SYNC_HORIZON_DAYS = 7L
        private const val MIN_TRIGGER_DELAY_MS = 1_000L
        private const val MIN_OVERDUE_TRIGGER_DELAY_MS = 1_500L
        private const val CATCHUP_OVERDUE_THRESHOLD_MS = 60_000L
        private const val CATCHUP_BATCH_MIN_COUNT = 3

        private const val PRIMARY_CODE_BASE = 1_000_000
        private const val BACKUP_CODE_BASE = 1_500_000
        private const val CODE_RANGE = 400_000

        /**
         * Pure helper for Decision D4 + N2-14 tiered scheduling (unit-testable).
         */
        fun shouldUseAlarmClock(
            ackMode: AckMode,
            isEarlyDeadlineLead: Boolean,
            isBackup: Boolean,
            nagCount: Int,
            confirmNoAlarmClock: Boolean = false,
        ): Boolean = !isBackup &&
            !isEarlyDeadlineLead &&
            nagCount == 0 &&
            (ackMode == AckMode.ALARM || (ackMode == AckMode.CONFIRM && !confirmNoAlarmClock))

        fun requestCodeFor(occurrenceId: String, isBackup: Boolean): Int {
            val hash = NotificationIds.stableHashPositive(occurrenceId) % CODE_RANGE
            return (if (isBackup) BACKUP_CODE_BASE else PRIMARY_CODE_BASE) + hash
        }
    }
}
