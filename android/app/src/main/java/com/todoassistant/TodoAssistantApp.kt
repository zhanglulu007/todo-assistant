package com.todoassistant

import android.app.Application
import android.content.res.Configuration as AndroidConfiguration
import android.os.UserManager
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.platform.AppStartup
import com.todoassistant.platform.ProcessStartTracker
import com.todoassistant.reminder.ReminderNotificationHelper
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Provider

@HiltAndroidApp
class TodoAssistantApp : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var appStartupProvider: Provider<AppStartup>

    @Inject
    lateinit var widgetUpdaterProvider: Provider<WidgetUpdater>

    @Inject
    lateinit var preferencesRepositoryProvider: Provider<DevicePreferencesRepository>

    private val configScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastNightModeMask: Int = AndroidConfiguration.UI_MODE_NIGHT_UNDEFINED

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        ProcessStartTracker.markApplicationCreated()
        super.onCreate()
        lastNightModeMask = resources.configuration.uiMode and AndroidConfiguration.UI_MODE_NIGHT_MASK
        val migratedFromV1 = ReminderNotificationHelper.ensureChannels(this)
        val startup = appStartupProvider.get()
        if (migratedFromV1) {
            startup.markV2ChannelsMigrated()
        }
        startup.ensureStarted(reason = "application_on_create")
    }

    override fun onConfigurationChanged(newConfig: AndroidConfiguration) {
        super.onConfigurationChanged(newConfig)
        val nightMask = newConfig.uiMode and AndroidConfiguration.UI_MODE_NIGHT_MASK
        if (nightMask == lastNightModeMask) return
        lastNightModeMask = nightMask
        if (getSystemService(UserManager::class.java)?.isUserUnlocked != true) return
        val themeMode = runCatching { preferencesRepositoryProvider.get().cachedThemeMode }
            .getOrDefault(DevicePreferencesRepository.THEME_MODE_SYSTEM)
        if (themeMode == DevicePreferencesRepository.THEME_MODE_SYSTEM) {
            configScope.launch {
                runCatching { widgetUpdaterProvider.get().updateAllWidgets() }
            }
        }
    }
}
