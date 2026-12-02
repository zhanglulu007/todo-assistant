package com.todoassistant

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.todoassistant.platform.AppStartup
import com.todoassistant.platform.ProcessStartTracker
import com.todoassistant.reminder.ReminderNotificationHelper
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import javax.inject.Provider

@HiltAndroidApp
class TodoAssistantApp : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var appStartupProvider: Provider<AppStartup>

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        ProcessStartTracker.markApplicationCreated()
        super.onCreate()
        val migratedFromV1 = ReminderNotificationHelper.ensureChannels(this)
        val startup = appStartupProvider.get()
        if (migratedFromV1) {
            startup.markV2ChannelsMigrated()
        }
        startup.ensureStarted(reason = "application_on_create")
    }
}
