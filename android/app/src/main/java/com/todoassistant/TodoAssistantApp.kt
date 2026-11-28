package com.todoassistant

import android.app.Application
import android.os.UserManager
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.platform.ProcessStartTracker
import com.todoassistant.platform.SystemIntegrationCoordinator
import com.todoassistant.reminder.AlarmConstants
import com.todoassistant.reminder.OccurrenceAlarmScheduler
import com.todoassistant.reminder.ReminderNotificationHelper
import com.todoassistant.sync.SyncTriggerCoordinator
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Provider

@HiltAndroidApp
class TodoAssistantApp : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var preferencesProvider: Provider<DevicePreferencesRepository>

    @Inject
    lateinit var todoRepositoryProvider: Provider<TodoRepository>

    @Inject
    lateinit var occurrenceAlarmSchedulerProvider: Provider<OccurrenceAlarmScheduler>

    @Inject
    lateinit var syncTriggerCoordinatorProvider: Provider<SyncTriggerCoordinator>

    @Inject
    lateinit var systemIntegrationCoordinatorProvider: Provider<SystemIntegrationCoordinator>

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        ProcessStartTracker.markApplicationCreated()
        super.onCreate()
        ReminderNotificationHelper.ensureChannels(this)

        // Initialize persistent UUIDv7 deviceId, HLC clock, recurring window, exact alarms,
        // and automatic LAN sync triggers only when CE storage is unlocked.
        val userManager = getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked == true) {
            syncTriggerCoordinatorProvider.get().start()
            systemIntegrationCoordinatorProvider.get().start()
            appScope.launch {
                runCatching {
                    preferencesProvider.get().getOrCreateDeviceId()
                    val nowMs = System.currentTimeMillis()
                    val expanded = todoRepositoryProvider.get().initializeAndExpand(nowMs)
                    val synced = occurrenceAlarmSchedulerProvider.get().syncAllAlarms(nowMs)
                    Log.i(
                        AlarmConstants.PROD_LOG_TAG,
                        "APP_STARTUP_SYNC expanded=$expanded syncedAlarms=$synced",
                    )
                }.onFailure { err ->
                    Log.e(AlarmConstants.PROD_LOG_TAG, "APP_STARTUP_SYNC_ERROR err=${err.message}", err)
                }
            }
        }
    }
}
