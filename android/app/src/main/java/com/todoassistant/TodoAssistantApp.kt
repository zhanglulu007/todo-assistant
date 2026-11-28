package com.todoassistant

import android.app.Application
import android.os.UserManager
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.platform.ProcessStartTracker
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
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onCreate() {
        ProcessStartTracker.markApplicationCreated()
        super.onCreate()
        ReminderNotificationHelper.ensureChannels(this)

        // Ensure persistent UUIDv7 deviceId is initialized on first launch (only when CE storage is unlocked).
        val userManager = getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked == true) {
            appScope.launch {
                runCatching { preferencesProvider.get().getOrCreateDeviceId() }
            }
        }
    }
}
