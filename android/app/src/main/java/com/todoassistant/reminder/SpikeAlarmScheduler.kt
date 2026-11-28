package com.todoassistant.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.todoassistant.MainActivity
import com.todoassistant.data.local.SpikeAlarmLogDao
import com.todoassistant.data.local.SpikeAlarmLogEntity
import com.todoassistant.domain.SpikeAlarmStatus
import com.todoassistant.platform.ProcessStartTracker
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SpikeAlarmScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: SpikeAlarmLogDao,
) {
    private val alarmManager = context.getSystemService(AlarmManager::class.java)

    suspend fun scheduleTestAlarm(
        delayMillis: Long,
        label: String,
        strongReminder: Boolean,
        parentAlarmId: Long? = null,
    ): SpikeAlarmLogEntity = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val safeDelay = delayMillis.coerceAtLeast(1_000L)
        val triggerAt = now + safeDelay

        val entity = SpikeAlarmLogEntity(
            label = label,
            createdAt = now,
            scheduledAt = triggerAt,
            status = SpikeAlarmStatus.SCHEDULED,
            strongReminder = strongReminder,
            parentAlarmId = parentAlarmId,
            updatedAt = now,
        )
        val id = dao.insert(entity)
        val saved = entity.copy(id = id)

        ProcessStartTracker.recordScheduledInThisProcess(id)
        registerAlarmClock(saved, triggerAt)

        Log.i(
            AlarmConstants.LOG_TAG,
            "SCHEDULE id=$id label=\"$label\" delayMs=$safeDelay triggerAt=$triggerAt strong=$strongReminder canExact=${alarmManager.canScheduleExactAlarms()}",
        )
        saved
    }

    fun registerAlarmClock(entity: SpikeAlarmLogEntity, triggerAtMs: Long = entity.scheduledAt) {
        val showIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val operationIntent = requireNotNull(
            buildFirePendingIntent(
                alarmId = entity.id,
                label = entity.label,
                scheduledAt = entity.scheduledAt,
                strongReminder = entity.strongReminder,
            ),
        ) { "PendingIntent.getBroadcast returned null for alarm ${entity.id}" }

        val info = AlarmManager.AlarmClockInfo(triggerAtMs, showIntent)
        runCatching {
            alarmManager.setAlarmClock(info, operationIntent)
        }.onFailure { err ->
            Log.e(
                AlarmConstants.LOG_TAG,
                "SCHEDULE_FAILED id=${entity.id} canExact=${alarmManager.canScheduleExactAlarms()} error=${err.message}",
                err,
            )
            throw err
        }
    }

    fun cancelAlarm(alarmId: Long) {
        val pending = buildFirePendingIntent(
            alarmId = alarmId,
            label = "",
            scheduledAt = 0L,
            strongReminder = false,
            flags = PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        if (pending != null) {
            alarmManager.cancel(pending)
            pending.cancel()
        }
    }

    suspend fun rescheduleAllPending(reason: String): Int = withContext(Dispatchers.IO) {
        val pending = dao.getPendingScheduled()
        val now = System.currentTimeMillis()
        var rescheduled = 0
        for (item in pending) {
            val triggerAt = if (item.scheduledAt <= now) now + 1_000L else item.scheduledAt
            runCatching {
                registerAlarmClock(item, triggerAt)
                rescheduled += 1
                Log.i(
                    AlarmConstants.LOG_TAG,
                    "RESCHEDULE reason=$reason id=${item.id} scheduledAt=${item.scheduledAt} triggerAt=$triggerAt strong=${item.strongReminder}",
                )
            }.onFailure { err ->
                Log.e(
                    AlarmConstants.LOG_TAG,
                    "RESCHEDULE_FAILED reason=$reason id=${item.id} error=${err.message}",
                    err,
                )
            }
        }
        Log.i(
            AlarmConstants.LOG_TAG,
            "RESCHEDULE_SUMMARY reason=$reason totalPending=${pending.size} rescheduled=$rescheduled",
        )
        rescheduled
    }

    suspend fun markDone(alarmId: Long) = withContext(Dispatchers.IO) {
        ReminderNotificationHelper.cancelNotification(context, alarmId)
        val now = System.currentTimeMillis()
        val updated = dao.updateStatus(alarmId, SpikeAlarmStatus.DONE, now)
        Log.i(AlarmConstants.LOG_TAG, "ACTION_DONE id=$alarmId rowsUpdated=$updated at=$now")
    }

    suspend fun snooze(
        alarmId: Long,
        snoozeMinutes: Long = AlarmConstants.DEFAULT_SNOOZE_MINUTES,
    ): SpikeAlarmLogEntity = withContext(Dispatchers.IO) {
        ReminderNotificationHelper.cancelNotification(context, alarmId)
        val now = System.currentTimeMillis()
        val existing = dao.getById(alarmId)
        dao.updateStatus(alarmId, SpikeAlarmStatus.SNOOZED, now)

        val baseLabel = existing?.label?.substringBefore(" (稍后)") ?: "提醒 #$alarmId"
        val next = scheduleTestAlarm(
            delayMillis = snoozeMinutes * 60_000L,
            label = "$baseLabel (稍后)",
            strongReminder = existing?.strongReminder ?: false,
            parentAlarmId = alarmId,
        )
        Log.i(
            AlarmConstants.LOG_TAG,
            "ACTION_SNOOZE oldId=$alarmId newId=${next.id} snoozeMinutes=$snoozeMinutes nextTriggerAt=${next.scheduledAt}",
        )
        next
    }

    suspend fun clearAllLogs() = withContext(Dispatchers.IO) {
        val all = dao.getAll()
        for (item in all) {
            if (item.status == SpikeAlarmStatus.SCHEDULED) {
                cancelAlarm(item.id)
            }
            ReminderNotificationHelper.cancelNotification(context, item.id)
        }
        dao.deleteAll()
        Log.i(AlarmConstants.LOG_TAG, "CLEAR_LOGS removed=${all.size}")
    }

    private fun buildFirePendingIntent(
        alarmId: Long,
        label: String,
        scheduledAt: Long,
        strongReminder: Boolean,
        flags: Int = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    ): PendingIntent? {
        val intent = Intent(context, AlarmFireReceiver::class.java).apply {
            action = AlarmConstants.ACTION_ALARM_FIRE
            data = Uri.parse("todoassistant://alarm/$alarmId")
            putExtra(AlarmConstants.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmConstants.EXTRA_LABEL, label)
            putExtra(AlarmConstants.EXTRA_SCHEDULED_AT, scheduledAt)
            putExtra(AlarmConstants.EXTRA_STRONG_REMINDER, strongReminder)
        }
        return PendingIntent.getBroadcast(
            context,
            (alarmId and 0x7FFF_FFFFL).toInt(),
            intent,
            flags,
        )
    }
}
