package com.todoassistant

import android.app.Application
import android.os.UserManager
import android.util.Log
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.platform.ProcessStartTracker
import com.todoassistant.reminder.AlarmConstants
import com.todoassistant.reminder.OccurrenceAlarmScheduler
import com.todoassistant.reminder.ReminderNotificationHelper
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Provider

@HiltAndroidApp
class TodoAssistantApp : Application() {

    @Inject
    lateinit var preferencesProvider: Provider<DevicePreferencesRepository>

    @Inject
    lateinit var todoRepositoryProvider: Provider<TodoRepository>

    @Inject
    lateinit var occurrenceAlarmSchedulerProvider: Provider<OccurrenceAlarmScheduler>

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onCreate() {
        ProcessStartTracker.markApplicationCreated()
        super.onCreate()
        ReminderNotificationHelper.ensureChannels(this)

        // Initialize persistent UUIDv7 deviceId, HLC clock, recurring window, and exact alarms
        // only when CE storage is unlocked.
        val userManager = getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked == true) {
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
