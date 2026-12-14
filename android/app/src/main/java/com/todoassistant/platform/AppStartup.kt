package com.todoassistant.platform

import android.content.Context
import android.os.UserManager
import android.util.Log
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.platform.dnd.SystemDndMonitor
import com.todoassistant.platform.hyperos.aikey.AiKeyController
import com.todoassistant.platform.hyperos.shizuku.ShizukuAvailability
import com.todoassistant.platform.hyperos.shizuku.XmsfFirewallController
import com.todoassistant.reminder.AlarmConstants
import com.todoassistant.reminder.DailyMaintenanceScheduler
import com.todoassistant.reminder.MissedSummaryScheduler
import com.todoassistant.reminder.OccurrenceAlarmScheduler
import com.todoassistant.reminder.ReminderNotificationHelper
import com.todoassistant.sync.SyncTriggerCoordinator
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * T-A5 / R-04: Idempotent post-CE-unlock application bootstrap shared by
 * [com.todoassistant.TodoAssistantApp], [com.todoassistant.reminder.BootReceiver],
 * and `ACTION_USER_UNLOCKED` so Direct Boot processes never stay stuck with unstarted coordinators.
 */
@Singleton
class AppStartup @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencesProvider: Provider<DevicePreferencesRepository>,
    private val todoRepositoryProvider: Provider<TodoRepository>,
    private val occurrenceAlarmSchedulerProvider: Provider<OccurrenceAlarmScheduler>,
    private val syncTriggerCoordinatorProvider: Provider<SyncTriggerCoordinator>,
    private val systemIntegrationCoordinatorProvider: Provider<SystemIntegrationCoordinator>,
    private val systemDndMonitorProvider: Provider<SystemDndMonitor>,
    private val missedSummarySchedulerProvider: Provider<MissedSummaryScheduler>,
    private val dailyMaintenanceSchedulerProvider: Provider<DailyMaintenanceScheduler>,
    private val widgetUpdaterProvider: Provider<WidgetUpdater>,
    private val shizukuAvailabilityProvider: Provider<ShizukuAvailability>,
    private val xmsfFirewallControllerProvider: Provider<XmsfFirewallController>,
    private val aiKeyControllerProvider: Provider<AiKeyController>,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val coordinatorsStarted = AtomicBoolean(false)
    private val pendingV2ChannelsNotice = AtomicBoolean(false)

    fun markV2ChannelsMigrated() {
        pendingV2ChannelsNotice.set(true)
    }

    fun isUserUnlocked(): Boolean {
        val userManager = context.getSystemService(UserManager::class.java)
        return userManager?.isUserUnlocked == true
    }

    /**
     * Ensures background coordinators and initial data/alarm sync are running once CE storage is unlocked.
     * Safe to call repeatedly from Application.onCreate, BootReceiver, and ACTION_USER_UNLOCKED.
     */
    fun ensureStarted(reason: String, runAsyncSync: Boolean = true) {
        if (!isUserUnlocked()) {
            Log.i(AlarmConstants.PROD_LOG_TAG, "APP_STARTUP_DEFERRED reason=$reason user_locked")
            return
        }

        val firstStart = coordinatorsStarted.compareAndSet(false, true)
        if (firstStart) {
            Log.i(AlarmConstants.PROD_LOG_TAG, "APP_STARTUP_COORDINATORS_START reason=$reason")
            systemDndMonitorProvider.get().start()
            shizukuAvailabilityProvider.get().start()
            aiKeyControllerProvider.get().start()
            syncTriggerCoordinatorProvider.get().start()
            systemIntegrationCoordinatorProvider.get().start()
        }

        if (runAsyncSync) {
            appScope.launch {
                runCatching {
                    runStartupMaintenance(reason)
                }.onFailure { err ->
                    Log.e(AlarmConstants.PROD_LOG_TAG, "APP_STARTUP_SYNC_ERROR reason=$reason err=${err.message}", err)
                }
            }
        }
    }

    suspend fun runStartupMaintenance(reason: String, nowMs: Long = System.currentTimeMillis()) {
        if (!isUserUnlocked()) return
        val migratedNow = ReminderNotificationHelper.ensureChannels(context)
        if (migratedNow || pendingV2ChannelsNotice.compareAndSet(true, false)) {
            preferencesProvider.get().setV2ChannelsNoticePending(true)
        }
        preferencesProvider.get().warmupCaches()
        preferencesProvider.get().getOrCreateDeviceId()
        // Phase 2 crash self-recovery: never leave com.xiaomi.xmsf blocked if process died mid-window.
        runCatching { xmsfFirewallControllerProvider.get().releaseActiveSessionIfNeeded() }
        val expanded = todoRepositoryProvider.get().initializeAndExpand(nowMs)
        val synced = occurrenceAlarmSchedulerProvider.get().syncAllAlarms(nowMs)
        missedSummarySchedulerProvider.get().checkAndScheduleOnStartup(nowMs)
        dailyMaintenanceSchedulerProvider.get().scheduleNextMidnight(nowMs)
        dailyMaintenanceSchedulerProvider.get().scheduleNextWidgetBoundary(nowMs)
        widgetUpdaterProvider.get().updateAllWidgets()
        widgetUpdaterProvider.get().registerWidgetPreviews()
        Log.i(
            AlarmConstants.PROD_LOG_TAG,
            "APP_STARTUP_SYNC reason=$reason expanded=$expanded syncedAlarms=$synced",
        )
    }
}
