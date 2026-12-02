package com.todoassistant.platform

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import android.util.Log
import com.todoassistant.calendar.CalendarSyncManager
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.reminder.DailyMaintenanceScheduler
import com.todoassistant.reminder.LocalFireAlertDispatcher
import com.todoassistant.reminder.MissedSummaryScheduler
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.tile.QuickAddTileService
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
 * - Peer-fired sync alert delivery (P0-3)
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
    private val dailyMaintenanceScheduler: DailyMaintenanceScheduler,
    private val localFireAlertDispatcher: LocalFireAlertDispatcher,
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

        // P0-3: Deliver local notification / strong alarm immediately when PC fires first and pushes via sync.
        appScope.launch {
            todoRepository.peerFiredFlow.collect { event ->
                runCatching {
                    val item = todoRepository.getOccurrenceWithTask(event.occurrenceId) ?: return@runCatching
                    val occ = item.occurrence
                    val task = item.task
                    if (occ.deleted || task.deleted || task.archived || occ.state.isTerminal) return@runCatching
                    if (!event.isLeadReminder && occ.state != OccurrenceState.FIRED) return@runCatching
                    val nowMs = System.currentTimeMillis()
                    if (!LocalFireAlertDispatcher.isRecentPeerFired(occ.lastFiredAtMs, nowMs)) return@runCatching
                    localFireAlertDispatcher.deliverPeerFired(
                        occurrence = occ,
                        task = task,
                        nowMs = nowMs,
                        isLeadReminder = event.isLeadReminder,
                        firedLeadMinutes = event.firedLeadMinutes,
                        source = "ws_peer_sync",
                    )
                }.onFailure { err ->
                    Log.w(TAG, "PEER_FIRE_DELIVER_ERROR occId=${event.occurrenceId} err=${err.message}")
                }
            }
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
            dailyMaintenanceScheduler.scheduleNextWidgetBoundary()
        }.onFailure { err ->
            Log.w(TAG, "INTEGRATION_WIDGET_BOUNDARY_ERROR reason=$reason err=${err.message}")
        }

        runCatching {
            missedSummaryScheduler.autoCancelDigestIfAllResolved()
        }.onFailure { err ->
            Log.w(TAG, "INTEGRATION_DIGEST_AUTOCANCEL_ERROR reason=$reason err=${err.message}")
        }

        runCatching {
            calendarSyncManager.syncAllToCalendar()
        }.onFailure { err ->
            Log.w(TAG, "INTEGRATION_CALENDAR_ERROR reason=$reason err=${err.message}")
        }

        requestTilesListening()
    }

    fun requestQuickTimerTileListening() = requestTilesListening()

    fun requestTilesListening() {
        runCatching {
            TileService.requestListeningState(
                context,
                ComponentName(context, QuickTimerTileService::class.java),
            )
        }.onFailure { err ->
            Log.w(TAG, "TILE_REQUEST_LISTENING_ERROR tile=QuickTimer err=${err.message}")
        }
        runCatching {
            TileService.requestListeningState(
                context,
                ComponentName(context, QuickAddTileService::class.java),
            )
        }.onFailure { err ->
            Log.w(TAG, "TILE_REQUEST_LISTENING_ERROR tile=QuickAdd err=${err.message}")
        }
    }

    companion object {
        private const val TAG = "TodoSystemIntegration"
        private const val CHANGE_DEBOUNCE_MS = 500L
    }
}
