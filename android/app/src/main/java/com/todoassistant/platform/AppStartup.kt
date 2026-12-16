package com.todoassistant.platform

import android.content.Context
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import androidx.work.WorkManager
import com.todoassistant.BuildConfig
import com.todoassistant.calendar.CalendarSyncManager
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
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.sync.SyncTriggerCoordinator
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * T-A5 / R-04: Idempotent post-CE-unlock application bootstrap shared by
 * [com.todoassistant.TodoAssistantApp], [com.todoassistant.reminder.BootReceiver],
 * and `ACTION_USER_UNLOCKED` so Direct Boot processes never stay stuck with unstarted coordinators.
 *
 * Uses single-flight [maintenanceMutex] and skips redundant widget/calendar/preview/notification
 * storms during silent background cold starts (e.g., periodic SyncWorker waking with 0 changes).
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
    private val calendarSyncManagerProvider: Provider<CalendarSyncManager>,
    private val timerLiveUpdateControllerProvider: Provider<TimerLiveUpdateController>,
    private val widgetUpdaterProvider: Provider<WidgetUpdater>,
    private val shizukuAvailabilityProvider: Provider<ShizukuAvailability>,
    private val xmsfFirewallControllerProvider: Provider<XmsfFirewallController>,
    private val aiKeyControllerProvider: Provider<AiKeyController>,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val coordinatorsStarted = AtomicBoolean(false)
    private val pendingV2ChannelsNotice = AtomicBoolean(false)
    private val maintenanceMutex = Mutex()

    @Volatile
    private var lastMaintenanceCompletedElapsedMs: Long = 0L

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
        maintenanceMutex.withLock {
            val isCriticalBootstrap = reason.startsWith("boot_")
            val elapsedNow = SystemClock.elapsedRealtime()
            val sinceLast = elapsedNow - lastMaintenanceCompletedElapsedMs
            if (!isCriticalBootstrap && lastMaintenanceCompletedElapsedMs > 0L && sinceLast in 0L..DUPLICATE_STARTUP_COALESCE_MS) {
                Log.d(AlarmConstants.PROD_LOG_TAG, "APP_STARTUP_COALESCED reason=$reason sinceLastMs=$sinceLast")
                return@withLock
            }

            // TodoAssistantApp.onCreate already invoked ensureChannels synchronously.
            val migratedNow = if (reason == "application_on_create") {
                false
            } else {
                ReminderNotificationHelper.ensureChannels(context)
            }
            val prefs = preferencesProvider.get()
            if (migratedNow || pendingV2ChannelsNotice.compareAndSet(true, false)) {
                prefs.setV2ChannelsNoticePending(true)
            }
            prefs.warmupCaches()
            prefs.getOrCreateDeviceId()

            // Phase 2 crash self-recovery: never leave com.xiaomi.xmsf blocked if process died mid-window.
            runCatching { xmsfFirewallControllerProvider.get().releaseActiveSessionIfNeeded() }

            val repo = todoRepositoryProvider.get()
            val expanded = repo.initializeAndExpand(nowMs)
            val synced = occurrenceAlarmSchedulerProvider.get().syncAllAlarms(nowMs)
            missedSummarySchedulerProvider.get().checkAndScheduleOnStartup(nowMs)
            dailyMaintenanceSchedulerProvider.get().scheduleNextMidnight(nowMs)

            val todayEpochDay = Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()
            val dayRolledOver = prefs.lastWidgetSyncEpochDay != todayEpochDay
            val hasActiveTimers = runCatching { repo.getActiveTimersSnapshot().isNotEmpty() }.getOrDefault(false)
            val needsWidgetRefresh = isCriticalBootstrap || expanded > 0 || dayRolledOver || hasActiveTimers

            if (isCriticalBootstrap || hasActiveTimers) {
                runCatching { timerLiveUpdateControllerProvider.get().syncLiveTimerState(nowMs) }
            }
            if (needsWidgetRefresh) {
                dailyMaintenanceSchedulerProvider.get().scheduleNextWidgetBoundary(nowMs)
                widgetUpdaterProvider.get().updateAllWidgets()
            }
            if (isCriticalBootstrap || expanded > 0) {
                runCatching { calendarSyncManagerProvider.get().syncAllToCalendar() }
                runCatching { systemIntegrationCoordinatorProvider.get().requestTilesListening() }
            }
            // One-shot cleanup of orphaned Jetpack Glance SessionWorker jobs after migrating to native widgets.
            if (prefs.lastWidgetPreviewVersionCode < BuildConfig.VERSION_CODE) {
                runCatching {
                    val wm = WorkManager.getInstance(context)
                    wm.cancelAllWorkByTag("androidx.glance.session.SessionWorker")
                    wm.cancelUniqueWork("sessionManagerKeepAlive")
                }
            }
            // Gated once per BuildConfig.VERSION_CODE inside WidgetUpdater (~0.05ms no-op afterwards).
            widgetUpdaterProvider.get().registerWidgetPreviews()

            lastMaintenanceCompletedElapsedMs = SystemClock.elapsedRealtime()
            Log.i(
                AlarmConstants.PROD_LOG_TAG,
                "APP_STARTUP_SYNC reason=$reason expanded=$expanded syncedAlarms=$synced widgetRefresh=$needsWidgetRefresh timers=$hasActiveTimers",
            )
        }
    }

    companion object {
        private const val DUPLICATE_STARTUP_COALESCE_MS = 3_000L
    }
}
