package com.todoassistant.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.local.DndSilencedLogDao
import com.todoassistant.platform.SystemIntegrationCoordinator
import com.todoassistant.reminder.notify.DigestNotifier
import com.todoassistant.reminder.notify.ReminderHapticsPlayer
import com.todoassistant.reminder.notify.ReminderNotifier
import com.todoassistant.reminder.notify.TimerNotifier
import com.todoassistant.sync.SyncEngine
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId
import javax.inject.Inject

@AndroidEntryPoint
class OccurrenceActionReceiver : BroadcastReceiver() {

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var syncEngine: SyncEngine

    @Inject
    lateinit var timerNotifier: TimerNotifier

    @Inject
    lateinit var reminderNotifier: ReminderNotifier

    @Inject
    lateinit var digestNotifier: DigestNotifier

    @Inject
    lateinit var reminderHapticsPlayer: ReminderHapticsPlayer

    @Inject
    lateinit var dndSilencedLogDao: DndSilencedLogDao

    @Inject
    lateinit var missedSummaryScheduler: MissedSummaryScheduler

    @Inject
    lateinit var widgetUpdater: WidgetUpdater

    @Inject
    lateinit var dailyMaintenanceScheduler: DailyMaintenanceScheduler

    @Inject
    lateinit var systemIntegrationCoordinator: dagger.Lazy<SystemIntegrationCoordinator>

    @Inject
    lateinit var preferencesRepository: com.todoassistant.data.preferences.DevicePreferencesRepository

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return

        // Global digest actions (no occurrenceId required):
        if (action == AlarmConstants.ACTION_NOTIFIED_DIGEST_DISMISS_ALL) {
            Log.i(AlarmConstants.PROD_LOG_TAG, "NOTIFIED_DIGEST_DISMISSED_ALL")
            reminderNotifier.dismissNotifiedDigestAll()
            return
        }
        if (action == AlarmConstants.ACTION_DND_DIGEST_DISMISS) {
            Log.i(AlarmConstants.PROD_LOG_TAG, "DND_DIGEST_DISMISSED")
            digestNotifier.cancelDndDigest()
            systemIntegrationCoordinator.get().resetDndDigestLatch()
            val pendingResult = goAsync()
            appScope.launch {
                try {
                    dndSilencedLogDao.deleteAll()
                } finally {
                    pendingResult.finish()
                }
            }
            return
        }
        if (action == AlarmConstants.ACTION_WIDGET_START_TIMER) {
            val taskId = intent.getStringExtra(AlarmConstants.EXTRA_TASK_ID).orEmpty()
            if (taskId.isBlank()) return
            val pendingResult = goAsync()
            appScope.launch {
                try {
                    val nowMs = System.currentTimeMillis()
                    val started = todoRepository.startTimer(taskId, allowDuplicate = false)
                    if (started != null) {
                        timerNotifier.sync(nowMs)
                        dailyMaintenanceScheduler.scheduleNextWidgetBoundary(nowMs)
                        widgetUpdater.updateAllWidgets()
                        if (syncEngine.isPaired()) {
                            withTimeoutOrNull(IMMEDIATE_SYNC_TIMEOUT_MS) {
                                syncEngine.syncNow("widget_start_timer")
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(AlarmConstants.PROD_LOG_TAG, "WIDGET_START_TIMER_ERROR taskId=$taskId err=${t.message}", t)
                } finally {
                    pendingResult.finish()
                }
            }
            return
        }
        if (action == AlarmConstants.ACTION_WIDGET_START_ADHOC_TIMER) {
            val minutes = intent.getIntExtra(AlarmConstants.EXTRA_MINUTES, 15).coerceIn(1, 1440)
            val pendingResult = goAsync()
            appScope.launch {
                try {
                    val nowMs = System.currentTimeMillis()
                    val defaultAck = preferencesRepository.cachedTimerDefaultAckMode
                    todoRepository.startAdhocTimer(
                        title = "${minutes}分钟倒计时",
                        minutes = minutes,
                        ackMode = defaultAck,
                    )
                    timerNotifier.sync(nowMs)
                    dailyMaintenanceScheduler.scheduleNextWidgetBoundary(nowMs)
                    widgetUpdater.updateAllWidgets()
                    if (syncEngine.isPaired()) {
                        withTimeoutOrNull(IMMEDIATE_SYNC_TIMEOUT_MS) {
                            syncEngine.syncNow("widget_start_adhoc_timer")
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(AlarmConstants.PROD_LOG_TAG, "WIDGET_START_ADHOC_ERROR mins=$minutes err=${t.message}", t)
                } finally {
                    pendingResult.finish()
                }
            }
            return
        }

        val occurrenceId = intent.getStringExtra(AlarmConstants.EXTRA_OCCURRENCE_ID).orEmpty()
        if (occurrenceId.isBlank()) {
            Log.w(AlarmConstants.PROD_LOG_TAG, "OCC_ACTION_IGNORED action=$action missing occurrenceId")
            return
        }
        val timezone = intent.getStringExtra(AlarmConstants.EXTRA_TIMEZONE)
            ?.ifBlank { null }
            ?: ZoneId.systemDefault().id

        // Lightweight non-mutating actions:
        if (action == AlarmConstants.ACTION_OCCURRENCE_DISMISSED) {
            Log.i(AlarmConstants.PROD_LOG_TAG, "OCC_NOTIF_DISMISSED occId=$occurrenceId")
            val pendingResult = goAsync()
            appScope.launch {
                try {
                    reminderNotifier.refreshGroupSummary()
                } finally {
                    pendingResult.finish()
                }
            }
            return
        }
        if (action == AlarmConstants.ACTION_OCCURRENCE_ACKNOWLEDGE) {
            // R-01: Lead warning "知道了" — dismisses notification only; preserves DB state & upcoming deadline alarm!
            Log.i(AlarmConstants.PROD_LOG_TAG, "OCC_LEAD_ACKNOWLEDGED occId=$occurrenceId")
            val pendingResult = goAsync()
            appScope.launch {
                try {
                    reminderNotifier.cancelOccurrenceNotification(occurrenceId)
                } finally {
                    pendingResult.finish()
                }
            }
            return
        }

        val powerManager = context.getSystemService(PowerManager::class.java)
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "TodoAssistant:OccAction#$occurrenceId",
        ).apply {
            setReferenceCounted(false)
            acquire(12_000L)
        }

        val pendingResult = goAsync()
        appScope.launch {
            try {
                val nowMs = System.currentTimeMillis()
                AlarmRingerService.dismissOccurrence(context.applicationContext, occurrenceId)
                reminderHapticsPlayer.clearOccurrence(occurrenceId)
                dndSilencedLogDao.deleteByOccurrenceId(occurrenceId)
                reminderNotifier.removeFromNotifiedDigest(occurrenceId)

                when (action) {
                    AlarmConstants.ACTION_OCCURRENCE_DONE -> todoRepository.markDone(occurrenceId, nowMs)
                    AlarmConstants.ACTION_OCCURRENCE_SNOOZE_10M -> todoRepository.snoozeMinutes(occurrenceId, 10, nowMs)
                    AlarmConstants.ACTION_TIMER_EXTEND_5M -> todoRepository.extendMinutes(occurrenceId, 5, nowMs)
                    AlarmConstants.ACTION_TIMER_EXTEND_10M -> todoRepository.extendMinutes(occurrenceId, 10, nowMs)
                    AlarmConstants.ACTION_OCCURRENCE_SNOOZE_1H -> todoRepository.snoozeMinutes(occurrenceId, 60, nowMs)
                    AlarmConstants.ACTION_OCCURRENCE_SNOOZE_TONIGHT -> todoRepository.snoozeTonight(occurrenceId, nowMs, timezone)
                    AlarmConstants.ACTION_OCCURRENCE_SKIP -> todoRepository.markSkipped(occurrenceId, nowMs)
                    else -> Log.w(AlarmConstants.PROD_LOG_TAG, "OCC_ACTION_UNKNOWN action=$action occId=$occurrenceId")
                }
                Log.i(AlarmConstants.PROD_LOG_TAG, "OCC_ACTION_HANDLED action=$action occId=$occurrenceId")

                // P3 / W-01 Root Cause C: Converge ALL surfaces BEFORE pendingResult.finish()!
                timerNotifier.sync(nowMs)
                reminderNotifier.refreshGroupSummary()
                missedSummaryScheduler.autoCancelDigestIfAllResolved(nowMs)
                if (dndSilencedLogDao.getCount() == 0) {
                    digestNotifier.cancelDndDigest()
                    systemIntegrationCoordinator.get().resetDndDigestLatch()
                }
                widgetUpdater.updateAllWidgets()
                dailyMaintenanceScheduler.scheduleNextWidgetBoundary(nowMs)

                if (syncEngine.isPaired()) {
                    withTimeoutOrNull(IMMEDIATE_SYNC_TIMEOUT_MS) {
                        syncEngine.syncNow("notification_action")
                    }
                }
            } catch (t: Throwable) {
                Log.e(AlarmConstants.PROD_LOG_TAG, "OCC_ACTION_ERROR action=$action occId=$occurrenceId err=${t.message}", t)
            } finally {
                if (wakeLock.isHeld) {
                    wakeLock.release()
                }
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val IMMEDIATE_SYNC_TIMEOUT_MS = 4_000L
    }
}
