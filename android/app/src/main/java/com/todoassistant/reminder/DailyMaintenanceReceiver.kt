package com.todoassistant.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.UserManager
import android.util.Log
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.platform.AppStartup
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class DailyMaintenanceReceiver : BroadcastReceiver() {

    @Inject
    lateinit var appStartup: AppStartup

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var alarmScheduler: OccurrenceAlarmScheduler

    @Inject
    lateinit var missedSummaryScheduler: MissedSummaryScheduler

    @Inject
    lateinit var dailyMaintenanceScheduler: DailyMaintenanceScheduler

    @Inject
    lateinit var widgetUpdater: WidgetUpdater

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val userManager = context.getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked != true) return

        val powerManager = context.getSystemService(PowerManager::class.java)
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "TodoAssistant:DailyMaint",
        ).apply {
            setReferenceCounted(false)
            acquire(15_000L)
        }

        val pendingResult = goAsync()
        appScope.launch {
            try {
                appStartup.ensureStarted(reason = "maint_$action", runAsyncSync = false)
                val nowMs = System.currentTimeMillis()
                when (action) {
                    DailyMaintenanceScheduler.ACTION_DAILY_MAINTENANCE -> {
                        val expanded = todoRepository.expandRecurringWindow(nowMs = nowMs)
                        // Unconditional syncAllAlarms so the 7-day rolling alarm window always advances (R-05).
                        val synced = alarmScheduler.syncAllAlarms(nowMs)
                        missedSummaryScheduler.scheduleNextDigest(nowMs)
                        widgetUpdater.updateAllWidgets()
                        dailyMaintenanceScheduler.scheduleNextMidnight(nowMs)
                        dailyMaintenanceScheduler.scheduleNextWidgetBoundary(nowMs)
                        Log.i(
                            AlarmConstants.PROD_LOG_TAG,
                            "DAILY_MAINTENANCE_DONE expanded=$expanded syncedAlarms=$synced",
                        )
                    }

                    DailyMaintenanceScheduler.ACTION_WIDGET_BOUNDARY -> {
                        widgetUpdater.updateAllWidgets()
                        dailyMaintenanceScheduler.scheduleNextWidgetBoundary(nowMs)
                        Log.i(AlarmConstants.PROD_LOG_TAG, "WIDGET_BOUNDARY_REFRESHED")
                    }
                }
            } catch (t: Throwable) {
                Log.e(AlarmConstants.PROD_LOG_TAG, "DAILY_MAINTENANCE_ERROR action=$action err=${t.message}", t)
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
                pendingResult.finish()
            }
        }
    }
}
