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
import com.todoassistant.domain.TriggerType
import com.todoassistant.sync.SyncEngine
import com.todoassistant.widget.WidgetUpdater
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
    lateinit var localFireAlertDispatcher: LocalFireAlertDispatcher

    @Inject
    lateinit var widgetUpdater: WidgetUpdater

    @Inject
    lateinit var dailyMaintenanceScheduler: DailyMaintenanceScheduler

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
            acquire(12_000L)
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

                // P0-3: If a peer device (e.g. Windows PC with slight clock lead) already synced `FIRED`
                // before our local alarm woke up, still alert locally once without mutating Room again.
                if (occ.state == OccurrenceState.FIRED &&
                    LocalFireAlertDispatcher.isRecentPeerFired(occ.lastFiredAtMs, nowMs) &&
                    !localFireAlertDispatcher.hasLocallyAlerted(occ.id, occ.nagCount, occ.lastFiredAtMs, nowMs = nowMs)
                ) {
                    Log.i(
                        AlarmConstants.PROD_LOG_TAG,
                        "OCC_FIRE_PEER_CATCHUP_PRE occId=$occurrenceId nag=${occ.nagCount} backup=$isBackup",
                    )
                    localFireAlertDispatcher.deliverPeerFired(
                        occurrence = occ,
                        task = current.task,
                        nowMs = nowMs,
                        source = "alarm_pre_peer_catchup",
                    )
                    if (occ.nextFireAtMs != null) {
                        alarmScheduler.scheduleOccurrenceAlarms(occ, current.task)
                    } else {
                        alarmScheduler.cancelAlarmsOnly(occurrenceId)
                    }
                    widgetUpdater.updateAllWidgets()
                    dailyMaintenanceScheduler.scheduleNextWidgetBoundary(nowMs)
                    return@launch
                }

                val nextFire = occ.nextFireAtMs
                if (nextFire == null || nowMs < nextFire - EARLY_TOLERANCE_MS) {
                    Log.i(
                        AlarmConstants.PROD_LOG_TAG,
                        "OCC_FIRE_SKIP_STALE occId=$occurrenceId backup=$isBackup nowMs=$nowMs nextFire=$nextFire",
                    )
                    return@launch
                }

                // M2 Pre-Fire Quick Check (strict 1.5s timeout)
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
                        // Peer already fired (e.g. PC fired 1-2s early) -> do NOT suppress! Deliver locally below.
                        refreshed.occurrence.state == OccurrenceState.FIRED &&
                            LocalFireAlertDispatcher.isRecentPeerFired(refreshed.occurrence.lastFiredAtMs, checkNowMs) -> null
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
                        widgetUpdater.updateAllWidgets()
                        return@launch
                    }

                    // P0-3: Peer fired first and advanced state to FIRED; deliver local notification/alarm
                    // without calling processFire() again (avoids double nagCount / HLC write conflict).
                    if (refreshed != null &&
                        refreshed.occurrence.state == OccurrenceState.FIRED &&
                        LocalFireAlertDispatcher.isRecentPeerFired(refreshed.occurrence.lastFiredAtMs, checkNowMs)
                    ) {
                        Log.i(
                            AlarmConstants.PROD_LOG_TAG,
                            "OCC_FIRE_PEER_CATCHUP_POST occId=$occurrenceId nag=${refreshed.occurrence.nagCount} backup=$isBackup",
                        )
                        localFireAlertDispatcher.deliverPeerFired(
                            occurrence = refreshed.occurrence,
                            task = refreshed.task,
                            nowMs = checkNowMs,
                            source = "alarm_post_peer_catchup",
                        )
                        if (refreshed.occurrence.nextFireAtMs != null) {
                            alarmScheduler.scheduleOccurrenceAlarms(refreshed.occurrence, refreshed.task)
                        } else {
                            alarmScheduler.cancelAlarmsOnly(occurrenceId)
                        }
                        widgetUpdater.updateAllWidgets()
                        dailyMaintenanceScheduler.scheduleNextWidgetBoundary(checkNowMs)
                        return@launch
                    }
                }

                val fireNowMs = System.currentTimeMillis()
                val quietPolicy = preferencesRepository.getQuietHoursPolicy()
                val localTz = ZoneId.systemDefault().id

                when (
                    val result = todoRepository.processFire(
                        occurrenceId = occurrenceId,
                        firedAtMs = fireNowMs,
                        quietHoursPolicy = quietPolicy,
                        localTimezone = localTz,
                    )
                ) {
                    FireProcessingResult.NoOp -> {
                        Log.i(AlarmConstants.PROD_LOG_TAG, "OCC_FIRE_NOOP occId=$occurrenceId backup=$isBackup")
                        alarmScheduler.cancelAlarmsOnly(occurrenceId)
                    }

                    is FireProcessingResult.Handled -> {
                        Log.i(
                            AlarmConstants.PROD_LOG_TAG,
                            "OCC_FIRED occId=$occurrenceId backup=$isBackup notify=${result.shouldNotify} " +
                                "quiet=${result.suppressedByQuietHours} autoDone=${result.autoCompleted} " +
                                "missed=${result.transitionedToMissed} state=${result.occurrence.state.wireName} " +
                                "nag=${result.occurrence.nagCount} nextFire=${result.occurrence.nextFireAtMs}",
                        )

                        localFireAlertDispatcher.deliverLocalFireResult(result, fireNowMs)

                        if (result.occurrence.nextFireAtMs != null) {
                            alarmScheduler.scheduleOccurrenceAlarms(result.occurrence, result.task)
                        } else {
                            alarmScheduler.cancelAlarmsOnly(occurrenceId)
                        }

                        // W-01 Root Cause C: Direct widget update & next boundary before receiver finishes!
                        widgetUpdater.updateAllWidgets()
                        dailyMaintenanceScheduler.scheduleNextWidgetBoundary(fireNowMs)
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
