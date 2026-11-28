package com.todoassistant.reminder

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.UserManager
import android.util.Log
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.local.SyncPeerDao
import com.todoassistant.sync.SyncWorkScheduler
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Provider

@AndroidEntryPoint
class BootReceiver : BroadcastReceiver() {

    @Inject
    lateinit var schedulerProvider: Provider<SpikeAlarmScheduler>

    @Inject
    lateinit var todoRepositoryProvider: Provider<TodoRepository>

    @Inject
    lateinit var occurrenceAlarmSchedulerProvider: Provider<OccurrenceAlarmScheduler>

    @Inject
    lateinit var syncPeerDaoProvider: Provider<SyncPeerDao>

    @Inject
    lateinit var syncWorkSchedulerProvider: Provider<SyncWorkScheduler>

    @Inject
    lateinit var missedSummarySchedulerProvider: Provider<MissedSummaryScheduler>

    @Inject
    lateinit var timerLiveUpdateControllerProvider: Provider<TimerLiveUpdateController>

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in HANDLED_ACTIONS) return

        // Room lives in credential-encrypted storage; on LOCKED_BOOT_COMPLETED before first unlock
        // we must defer until BOOT_COMPLETED rather than crashing on locked storage.
        val userManager = context.getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked != true) {
            Log.i(
                AlarmConstants.LOG_TAG,
                "BOOT_DEFERRED action=$action reason=user_locked_waiting_for_unlock",
            )
            return
        }

        val powerManager = context.getSystemService(PowerManager::class.java)
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "TodoAssistant:BootReschedule",
        ).apply {
            setReferenceCounted(false)
            acquire(10_000L)
        }

        val pendingResult = goAsync()
        appScope.launch {
            try {
                ReminderNotificationHelper.ensureChannels(context.applicationContext)
                // M0 spike alarms
                schedulerProvider.get().rescheduleAllPending(reason = action)
                // M1 production recurring expansion & exact alarm rescheduling
                val nowMs = System.currentTimeMillis()
                val expanded = todoRepositoryProvider.get().initializeAndExpand(nowMs)
                val synced = occurrenceAlarmSchedulerProvider.get().syncAllAlarms(nowMs)
                Log.i(
                    AlarmConstants.PROD_LOG_TAG,
                    "BOOT_SYNC action=$action expanded=$expanded syncedAlarms=$synced",
                )
                // M2: Enqueue one-time sync & ensure periodic WorkManager sync after reboot if paired.
                if (syncPeerDaoProvider.get().getPrimaryPeer() != null) {
                    syncWorkSchedulerProvider.get().schedulePeriodicSync()
                    syncWorkSchedulerProvider.get().enqueueOneTimeSync(reason = "boot_$action")
                }
                // M3: Re-arm Daily Missed Summary alarm & restore Live Update countdown if active timers exist.
                missedSummarySchedulerProvider.get().checkAndScheduleOnStartup(nowMs)
                timerLiveUpdateControllerProvider.get().syncLiveTimerState(nowMs)
            } catch (t: Throwable) {
                Log.e(AlarmConstants.LOG_TAG, "BOOT_RESCHEDULE_ERROR action=$action error=${t.message}", t)
            } finally {
                if (wakeLock.isHeld) {
                    wakeLock.release()
                }
                pendingResult.finish()
            }
        }
    }

    companion object {
        private val HANDLED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
        )
    }
}
