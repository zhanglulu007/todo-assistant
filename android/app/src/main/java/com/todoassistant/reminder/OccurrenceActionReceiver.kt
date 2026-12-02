package com.todoassistant.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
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
    lateinit var missedSummaryScheduler: MissedSummaryScheduler

    @Inject
    lateinit var widgetUpdater: WidgetUpdater

    @Inject
    lateinit var dailyMaintenanceScheduler: DailyMaintenanceScheduler

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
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
            reminderNotifier.refreshGroupSummary()
            return
        }
        if (action == AlarmConstants.ACTION_OCCURRENCE_ACKNOWLEDGE) {
            // R-01: Lead warning "知道了" — dismisses notification only; preserves DB state & upcoming deadline alarm!
            Log.i(AlarmConstants.PROD_LOG_TAG, "OCC_LEAD_ACKNOWLEDGED occId=$occurrenceId")
            reminderNotifier.cancelOccurrenceNotification(occurrenceId)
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
