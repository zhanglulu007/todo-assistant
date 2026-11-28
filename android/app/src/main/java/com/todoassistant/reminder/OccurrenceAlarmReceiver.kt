package com.todoassistant.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.FireProcessingResult
import com.todoassistant.data.TodoRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class OccurrenceAlarmReceiver : BroadcastReceiver() {

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var alarmScheduler: OccurrenceAlarmScheduler

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        val nowMs = System.currentTimeMillis()
        val occurrenceId = intent?.getStringExtra(AlarmConstants.EXTRA_OCCURRENCE_ID).orEmpty()
        val isBackup = intent?.getBooleanExtra(AlarmConstants.EXTRA_IS_BACKUP, false) ?: false
        if (occurrenceId.isBlank()) {
            Log.w(AlarmConstants.PROD_LOG_TAG, "OCC_FIRE_IGNORED missing occurrenceId")
            return
        }

        val powerManager = context.getSystemService(PowerManager::class.java)
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "TodoAssistant:OccFire#$occurrenceId",
        ).apply {
            setReferenceCounted(false)
            acquire(10_000L)
        }

        val pendingResult = goAsync()
        appScope.launch {
            try {
                val current = todoRepository.getOccurrenceWithTask(occurrenceId)
                if (current == null || current.occurrence.deleted || current.task.deleted || current.task.archived) {
                    Log.i(AlarmConstants.PROD_LOG_TAG, "OCC_FIRE_SKIP_MISSING occId=$occurrenceId backup=$isBackup")
                    alarmScheduler.cancelAlarmsForOccurrence(occurrenceId)
                    return@launch
                }

                val occ = current.occurrence
                if (occ.state.isTerminal) {
                    Log.i(
                        AlarmConstants.PROD_LOG_TAG,
                        "OCC_FIRE_SKIP_TERMINAL occId=$occurrenceId state=${occ.state.wireName} backup=$isBackup",
                    )
                    alarmScheduler.cancelAlarmsOnly(occurrenceId)
                    return@launch
                }

                val nextFire = occ.nextFireAtMs
                if (nextFire == null || nowMs < nextFire - EARLY_TOLERANCE_MS) {
                    // Guard against redundant backup alarms (primary already fired and moved nextFire forward)
                    // or stale primary alarms after snooze/edit.
                    Log.i(
                        AlarmConstants.PROD_LOG_TAG,
                        "OCC_FIRE_SKIP_STALE occId=$occurrenceId backup=$isBackup nowMs=$nowMs nextFire=$nextFire",
                    )
                    return@launch
                }

                when (val result = todoRepository.processFire(occurrenceId, nowMs)) {
                    FireProcessingResult.NoOp -> {
                        Log.i(AlarmConstants.PROD_LOG_TAG, "OCC_FIRE_NOOP occId=$occurrenceId backup=$isBackup")
                        alarmScheduler.cancelAlarmsOnly(occurrenceId)
                    }

                    is FireProcessingResult.Handled -> {
                        Log.i(
                            AlarmConstants.PROD_LOG_TAG,
                            "OCC_FIRED occId=$occurrenceId backup=$isBackup notify=${result.shouldNotify} " +
                                "state=${result.occurrence.state.wireName} nag=${result.occurrence.nagCount} " +
                                "nextFire=${result.occurrence.nextFireAtMs}",
                        )
                        if (result.shouldNotify) {
                            ReminderNotificationHelper.showOccurrenceNotification(
                                context = context.applicationContext,
                                occurrence = result.occurrence,
                                task = result.task,
                                firedAtMs = nowMs,
                                isLeadReminder = result.isLeadReminder,
                                firedLeadMinutes = result.firedLeadMinutes,
                            )
                        }

                        if (result.occurrence.nextFireAtMs != null) {
                            alarmScheduler.scheduleOccurrenceAlarms(result.occurrence, result.task)
                        } else {
                            alarmScheduler.cancelAlarmsOnly(occurrenceId)
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(AlarmConstants.PROD_LOG_TAG, "OCC_FIRE_ERROR occId=$occurrenceId err=${t.message}", t)
            } finally {
                if (wakeLock.isHeld) {
                    wakeLock.release()
                }
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val EARLY_TOLERANCE_MS = 15_000L
    }
}
