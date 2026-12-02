package com.todoassistant.widget

import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.reminder.DailyMaintenanceScheduler
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.reminder.notify.TimerNotifier
import com.todoassistant.sync.SyncEngine
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
interface WidgetEntryPoint {
    fun todoRepository(): TodoRepository
    fun preferencesRepository(): DevicePreferencesRepository
    fun syncEngine(): SyncEngine
    fun widgetUpdater(): WidgetUpdater
    fun timerLiveUpdateController(): TimerLiveUpdateController
    fun timerNotifier(): TimerNotifier
    fun dailyMaintenanceScheduler(): DailyMaintenanceScheduler
}
