package com.todoassistant.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.FireProcessingResult
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.QuietHoursEngine
import com.todoassistant.sync.SyncEngine
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.ZoneId
import javax.inject.Inject

@AndroidEntryPoint
class OccurrenceAlarmReceiver : BroadcastReceiver() {

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var alarmScheduler: OccurrenceAlarmScheduler

    @Inject
    lateinit var syncEngine: SyncEngine

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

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

                // M2 Pre-Fire Quick Check (spec/protocol.md §5.6): strict 1.5s total timeout.
                // If PC already marked this occurrence done/skipped/snoozed/deleted, suppress notification!
                // If PC is offline or unreachable, ignore and fire notification reliably.
                if (syncEngine.isPaired()) {
                    syncEngine.quickCheckBeforeFire(SyncEngine.PRE_FIRE_TIMEOUT_MS)
                    val refreshed = todoRepository.getOccurrenceWithTask(occurrenceId)
                    val checkNowMs = System.currentTimeMillis()
                    val suppressReason = when {
                        refreshed == null || refreshed.occurrence.deleted -> "deleted"
                        refreshed.task.deleted || refreshed.task.archived -> "task_inactive"
                        refreshed.occurrence.state.isTerminal -> "state_${refreshed.occurrence.state.wireName}"
                        refreshed.occurrence.state == OccurrenceState.SNOOZED &&
                            (refreshed.occurrence.nextFireAtMs == null || refreshed.occurrence.nextFireAtMs > checkNowMs + EARLY_TOLERANCE_MS) -> "snoozed"
                        refreshed.occurrence.nextFireAtMs == null ||
                            checkNowMs < refreshed.occurrence.nextFireAtMs - EARLY_TOLERANCE_MS -> "rescheduled"
                        else -> null
                    }
                    if (suppressReason != null) {
                        Log.i(
                            AlarmConstants.PROD_LOG_TAG,
                            "OCC_FIRE_SUPPRESSED_BY_PC_SYNC occId=$occurrenceId reason=$suppressReason backup=$isBackup",
                        )
                        if (suppressReason == "snoozed" || suppressReason == "rescheduled") {
                            if (refreshed != null &&
                                !refreshed.occurrence.deleted &&
                                !refreshed.task.deleted &&
                                !refreshed.task.archived &&
                                refreshed.occurrence.nextFireAtMs != null
                            ) {
                                alarmScheduler.cancelAlarmsForOccurrence(occurrenceId)
                                alarmScheduler.scheduleOccurrenceAlarms(refreshed.occurrence, refreshed.task)
                            } else {
                                alarmScheduler.cancelAlarmsForOccurrence(occurrenceId)
                            }
                        } else {
                            alarmScheduler.cancelAlarmsForOccurrence(occurrenceId)
                        }
                        return@launch
                    }
                }

                val fireNowMs = System.currentTimeMillis()
                when (val result = todoRepository.processFire(occurrenceId, fireNowMs)) {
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
                            val quietPolicy = preferencesRepository.getQuietHoursPolicy()
                            val suppressedByQuietHours = QuietHoursEngine.shouldSuppressNotification(
                                nowMs = fireNowMs,
                                timezone = ZoneId.systemDefault().id,
                                ackMode = result.task.ackMode,
                                isLeadReminder = result.isLeadReminder,
                                policy = quietPolicy,
                            )
                            if (suppressedByQuietHours) {
                                Log.i(
                                    AlarmConstants.PROD_LOG_TAG,
                                    "OCC_FIRE_SUPPRESSED_QUIET_HOURS occId=$occurrenceId mode=${result.task.ackMode.wireName} lead=${result.isLeadReminder}",
                                )
                            } else {
                                ReminderNotificationHelper.showOccurrenceNotification(
                                    context = context.applicationContext,
                                    occurrence = result.occurrence,
                                    task = result.task,
                                    firedAtMs = fireNowMs,
                                    isLeadReminder = result.isLeadReminder,
                                    firedLeadMinutes = result.firedLeadMinutes,
                                )
                            }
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
