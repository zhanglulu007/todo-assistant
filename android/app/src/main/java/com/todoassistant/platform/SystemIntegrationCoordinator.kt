package com.todoassistant.platform

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import android.util.Log
import com.todoassistant.calendar.CalendarSyncManager
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.reminder.MissedSummaryScheduler
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.tile.QuickTimerTileService
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates M3 Android system integrations on startup and whenever local or remote synced data changes:
 * - Dedicated local CalendarContract sync
 * - Jetpack Glance home screen widgets
 * - Android 16/17 Live Updates countdown service
 * - Quick Settings Tile state refresh
 * - Daily Missed Summary Digest scheduling
 */
@OptIn(FlowPreview::class)
@Singleton
class SystemIntegrationCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val todoRepository: TodoRepository,
    private val calendarSyncManager: CalendarSyncManager,
    private val widgetUpdater: WidgetUpdater,
    private val timerLiveUpdateController: TimerLiveUpdateController,
    private val missedSummaryScheduler: MissedSummaryScheduler,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val started = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        Log.i(TAG, "Starting M3 SystemIntegrationCoordinator")

        // Initial pass on startup (after CE unlock)
        appScope.launch {
            runCatching {
                missedSummaryScheduler.checkAndScheduleOnStartup()
            }.onFailure { err ->
                Log.w(TAG, "STARTUP_MISSED_SUMMARY_ERROR err=${err.message}")
            }
            refreshAllIntegrations("startup")
        }

        // Observe ALL local + remote data changes (500ms debounce)
        appScope.launch {
            todoRepository.anyDataChangeFlow
                .debounce(CHANGE_DEBOUNCE_MS)
                .collect {
                    refreshAllIntegrations("data_change")
                }
        }
    }

    suspend fun refreshAllIntegrations(reason: String = "manual") {
        Log.i(TAG, "INTEGRATION_REFRESH_START reason=$reason")
        runCatching {
            timerLiveUpdateController.syncLiveTimerState()
        }.onFailure { err ->
            Log.w(TAG, "INTEGRATION_LIVE_TIMER_ERROR reason=$reason err=${err.message}")
        }

        runCatching {
            widgetUpdater.updateAllWidgets()
        }.onFailure { err ->
            Log.w(TAG, "INTEGRATION_WIDGET_ERROR reason=$reason err=${err.message}")
        }

        runCatching {
            calendarSyncManager.syncAllToCalendar()
        }.onFailure { err ->
            Log.w(TAG, "INTEGRATION_CALENDAR_ERROR reason=$reason err=${err.message}")
        }

        requestQuickTimerTileListening()
    }

    fun requestQuickTimerTileListening() {
        runCatching {
            TileService.requestListeningState(
                context,
                ComponentName(context, QuickTimerTileService::class.java),
            )
        }.onFailure { err ->
            Log.w(TAG, "TILE_REQUEST_LISTENING_ERROR err=${err.message}")
        }
    }

    companion object {
        private const val TAG = "TodoSystemIntegration"
        private const val CHANGE_DEBOUNCE_MS = 500L
    }
}
