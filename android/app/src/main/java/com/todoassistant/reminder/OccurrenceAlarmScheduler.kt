package com.todoassistant.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.todoassistant.MainActivity
import com.todoassistant.data.local.OccurrenceDao
import com.todoassistant.data.local.TaskDao
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Production exact alarm scheduler using `AlarmManager.setAlarmClock` + pre-armed backup alarm
 * for `confirm` and `alarm` occurrences per `spec/recurrence.md` §4.
 */
@Singleton
class OccurrenceAlarmScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val occurrenceDao: OccurrenceDao,
    private val taskDao: TaskDao,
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

        var scheduled = 0
        for (entity in candidates) {
            val occ = entity.toDomain()
            val task = taskMap[occ.taskId] ?: continue
            if (task.deleted || task.archived) continue
            val nextFire = occ.nextFireAtMs ?: continue
            val triggerAt = maxOf(nextFire, nowMs + MIN_OVERDUE_TRIGGER_DELAY_MS)
            runCatching {
                scheduleOccurrenceAlarms(occ, task, triggerAtOverrideMs = triggerAt)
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
            "SYNC_ALARMS totalCandidates=${candidates.size} scheduled=$scheduled canExact=${alarmManager.canScheduleExactAlarms()}",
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

        val primaryIntent = requireNotNull(
            buildFirePendingIntent(
                occurrenceId = occurrence.id,
                isBackup = false,
                expectedFireAtMs = nextFire,
            ),
        )
        setAlarmClockSafe(primaryTriggerAt, primaryIntent, occurrence.id, isBackup = false)

        // Pre-armed backup alarm (spec/recurrence.md §4):
        // Armed for confirm/alarm occurrences on main due / snooze / nag fires (not early deadline leads).
        val isEarlyDeadlineLead = task.triggerType == TriggerType.DEADLINE &&
            occurrence.scheduledAtMs != null &&
            nextFire < occurrence.scheduledAtMs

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
            setAlarmClockSafe(backupTriggerAt, backupIntent, occurrence.id, isBackup = true)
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
                "ALARM_ARMED occId=$occurrenceId backup=$isBackup triggerAt=$triggerAtMs",
            )
        }.onFailure { err ->
            Log.e(
                AlarmConstants.PROD_LOG_TAG,
                "ALARM_ARM_FAILED occId=$occurrenceId backup=$isBackup canExact=${alarmManager.canScheduleExactAlarms()} err=${err.message}",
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

        private const val PRIMARY_CODE_BASE = 1_000_000
        private const val BACKUP_CODE_BASE = 1_500_000
        private const val CODE_RANGE = 400_000

        fun requestCodeFor(occurrenceId: String, isBackup: Boolean): Int {
            val hash = ReminderNotificationHelper.stableHashPositive(occurrenceId) % CODE_RANGE
            return (if (isBackup) BACKUP_CODE_BASE else PRIMARY_CODE_BASE) + hash
        }
    }
}
