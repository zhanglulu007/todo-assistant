package com.todoassistant.platform

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.util.Log
import com.todoassistant.calendar.CalendarSyncManager
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.local.DndSilencedLogDao
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.platform.dnd.SystemDndMonitor
import com.todoassistant.reminder.DailyMaintenanceScheduler
import com.todoassistant.reminder.LocalFireAlertDispatcher
import com.todoassistant.reminder.MissedSummaryScheduler
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.reminder.notify.DigestNotifier
import com.todoassistant.reminder.notify.ReminderHapticsPlayer
import com.todoassistant.reminder.notify.ReminderNotifier
import com.todoassistant.reminder.notify.TimerNotifier
import com.todoassistant.tile.QuickAddTileService
import com.todoassistant.tile.QuickTimerTileService
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates M3 + v1.2 Android system integrations on data changes and screen wake transitions:
 * - Dedicated local CalendarContract sync
 * - Pure native home screen widgets
 * - Android 16/17 Live Updates countdown notifications
 * - Quick Settings Tile state refresh
 * - Daily Missed Summary Digest auto-cancel
 * - Peer-fired sync alert delivery (P0-3)
 * - System DND end -> N13 DND Digest + resolution cleanup (v1.2 Decision D14)
 * - Screen ON/OFF power gating for active countdown widgets & progress alarms
 */
@OptIn(FlowPreview::class)
@Singleton
class SystemIntegrationCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val todoRepository: TodoRepository,
    private val preferencesRepository: DevicePreferencesRepository,
    private val systemDndMonitor: SystemDndMonitor,
    private val screenStateTracker: ScreenStateTracker,
    private val dndSilencedLogDao: DndSilencedLogDao,
    private val digestNotifier: DigestNotifier,
    private val reminderNotifier: ReminderNotifier,
    private val reminderHapticsPlayer: ReminderHapticsPlayer,
    private val calendarSyncManager: CalendarSyncManager,
    private val widgetUpdater: WidgetUpdater,
    private val timerLiveUpdateController: TimerLiveUpdateController,
    private val timerNotifier: TimerNotifier,
    private val missedSummaryScheduler: MissedSummaryScheduler,
    private val dailyMaintenanceScheduler: DailyMaintenanceScheduler,
    private val localFireAlertDispatcher: LocalFireAlertDispatcher,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val started = AtomicBoolean(false)
    private val lastScreenWakeHandledElapsedMs = AtomicLong(0L)

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenStateTracker.onScreenOff()
                    appScope.launch {
                        runCatching { timerNotifier.rescheduleProgressForScreenState() }
                    }
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    screenStateTracker.onScreenOn()
                    val nowElapsed = SystemClock.elapsedRealtime()
                    val prev = lastScreenWakeHandledElapsedMs.get()
                    if (nowElapsed - prev < SCREEN_WAKE_DEDUP_MS) return
                    if (!lastScreenWakeHandledElapsedMs.compareAndSet(prev, nowElapsed)) return
                    appScope.launch {
                        handleScreenWakeCatchUp()
                    }
                }
            }
        }
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        Log.i(TAG, "Starting M3 SystemIntegrationCoordinator")

        registerScreenStateReceiver()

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

        // v1.2 (D14 / N13): Clean up DND log, haptics throttle, and single-card notified digest on resolution.
        appScope.launch {
            todoRepository.occurrenceResolvedFlow.collect { occurrenceId ->
                runCatching {
                    reminderHapticsPlayer.clearOccurrence(occurrenceId)
                    dndSilencedLogDao.deleteByOccurrenceId(occurrenceId)
                    reminderNotifier.removeFromNotifiedDigest(occurrenceId)
                    reminderNotifier.refreshGroupSummary()
                    if (dndSilencedLogDao.getCount() == 0) {
                        digestNotifier.cancelDndDigest()
                        resetDndDigestLatch()
                    }
                }.onFailure { err ->
                    Log.w(TAG, "OCC_RESOLVED_CLEANUP_ERROR occId=$occurrenceId err=${err.message}")
                }
            }
        }

        // v1.2 (D14 / N13): Post silent DND Digest when system DND turns off if any alerts were silenced.
        appScope.launch {
            systemDndMonitor.dndEndedFlow.collect { endedAtMs ->
                maybePostPendingDndDigest(endedAtMs, reason = "dnd_ended_broadcast")
            }
        }

        // Refresh widgets & catch up pending DND Digest whenever system DND / alarm volume changes
        // (including process restart or foreground resume after DND turned off while process was dead).
        appScope.launch {
            var lastActive: Boolean? = null
            var lastAudible: Boolean? = null
            systemDndMonitor.snapshot.collect { snap ->
                val changed = lastActive != null &&
                    (snap.active != lastActive || snap.canStrongAlarmAudiblyRing != lastAudible)
                lastActive = snap.active
                lastAudible = snap.canStrongAlarmAudiblyRing
                if (!snap.active) {
                    maybePostPendingDndDigest(snap.readAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(), reason = "dnd_inactive_check")
                }
                if (changed) {
                    runCatching { widgetUpdater.updateAllWidgets() }
                }
            }
        }
    }

    private fun registerScreenStateReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        runCatching {
            context.registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        }.onFailure { err ->
            Log.w(TAG, "SCREEN_RECEIVER_REGISTER_ERROR err=${err.message}")
        }
    }

    private suspend fun handleScreenWakeCatchUp() {
        val dirtyWidgets = screenStateTracker.consumeTimerWidgetsDirtyWhileScreenOff()
        val hasActiveTimers = runCatching { todoRepository.getActiveTimersSnapshot().isNotEmpty() }.getOrDefault(false)
        if (!hasActiveTimers && !dirtyWidgets) return
        if (hasActiveTimers) {
            runCatching { timerNotifier.sync(isProgressTick = true) }
                .onFailure { err -> Log.w(TAG, "SCREEN_WAKE_TIMER_SYNC_ERROR err=${err.message}") }
        }
        runCatching { widgetUpdater.updateActiveTimerWidgets() }
            .onFailure { err -> Log.w(TAG, "SCREEN_WAKE_WIDGET_ERROR err=${err.message}") }
    }

    private val dndDigestLastSignature = java.util.concurrent.atomic.AtomicReference<String?>(null)

    fun resetDndDigestLatch() {
        dndDigestLastSignature.set(null)
    }

    private suspend fun maybePostPendingDndDigest(nowMs: Long, reason: String) {
        runCatching {
            val settings = preferencesRepository.getDndStrategySettings()
            val silenced = dndSilencedLogDao.getAll()
            if (silenced.isEmpty()) {
                dndDigestLastSignature.set(null)
                return@runCatching
            }
            if (settings.digestOnDndEndEnabled) {
                val signature = buildString {
                    append(silenced.size)
                    append(':')
                    append(silenced.maxOf { it.silencedAtMs })
                    append(':')
                    silenced.sortedBy { it.occurrenceId }.forEach {
                        append(it.occurrenceId)
                        append(',')
                    }
                }
                if (dndDigestLastSignature.getAndSet(signature) != signature) {
                    digestNotifier.showDndDigest(silenced, nowMs)
                    Log.i(TAG, "DND_DIGEST_TRIGGERED reason=$reason count=${silenced.size}")
                }
            } else {
                dndSilencedLogDao.deleteAll()
                dndDigestLastSignature.set(null)
            }
            widgetUpdater.updateAllWidgets()
        }.onFailure { err ->
            Log.w(TAG, "DND_ENDED_DIGEST_ERROR reason=$reason err=${err.message}")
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
        private const val SCREEN_WAKE_DEDUP_MS = 2_000L
    }
}
