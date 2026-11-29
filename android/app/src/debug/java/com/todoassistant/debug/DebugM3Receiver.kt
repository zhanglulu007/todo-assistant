package com.todoassistant.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.todoassistant.calendar.CalendarSyncManager
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TaskDraft
import com.todoassistant.data.TodoRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.TriggerType
import com.todoassistant.reminder.MissedSummaryScheduler
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.sync.SyncEngine
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Debug-only exported BroadcastReceiver for ADB-driven M3 verification:
 * - `adb shell am broadcast -a com.todoassistant.DEBUG_CALENDAR_SYNC -n com.todoassistant/.debug.DebugM3Receiver`
 * - `adb shell am broadcast -a com.todoassistant.DEBUG_MISSED_SUMMARY -n com.todoassistant/.debug.DebugM3Receiver`
 * - `adb shell am broadcast -a com.todoassistant.DEBUG_START_LIVE_TIMER -n com.todoassistant/.debug.DebugM3Receiver --ei minutes 2 --es title "测试洗衣计时"`
 */
@AndroidEntryPoint
class DebugM3Receiver : BroadcastReceiver() {

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var calendarSyncManager: CalendarSyncManager

    @Inject
    lateinit var missedSummaryScheduler: MissedSummaryScheduler

    @Inject
    lateinit var timerLiveUpdateController: TimerLiveUpdateController

    @Inject
    lateinit var widgetUpdater: WidgetUpdater

    @Inject
    lateinit var syncEngine: SyncEngine

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            ACTION_DEBUG_CALENDAR_SYNC -> {
                val pendingResult = goAsync()
                appScope.launch {
                    try {
                        val result = calendarSyncManager.syncAllToCalendar()
                        Log.i(
                            TAG,
                            "DEBUG_CALENDAR_SYNC_RESULT perm=${result.permissionGranted} enabled=${result.enabled} " +
                                "created=${result.created} updated=${result.updated} deleted=${result.deleted} " +
                                "unchanged=${result.unchanged} totalMapped=${result.totalMapped} err=${result.error}",
                        )
                    } catch (t: Throwable) {
                        Log.e(TAG, "DEBUG_CALENDAR_SYNC_ERROR err=${t.message}", t)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_DEBUG_MISSED_SUMMARY -> {
                val pendingResult = goAsync()
                appScope.launch {
                    try {
                        val result = missedSummaryScheduler.triggerDigestNow(force = true)
                        Log.i(
                            TAG,
                            "DEBUG_MISSED_SUMMARY_RESULT posted=${result.posted} count=${result.itemCount} " +
                                "reason=${result.reason} digestDate=${result.digestDateIso}",
                        )
                    } catch (t: Throwable) {
                        Log.e(TAG, "DEBUG_MISSED_SUMMARY_ERROR err=${t.message}", t)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_DEBUG_START_LIVE_TIMER -> {
                val minutes = intent.getIntExtra(EXTRA_MINUTES, 2).coerceAtLeast(1)
                val title = intent.getStringExtra(EXTRA_TITLE)?.trim()?.ifBlank { null } ?: "测试洗衣计时"
                val pendingResult = goAsync()
                appScope.launch {
                    try {
                        val existing = todoRepository.getTimerTemplatesSnapshot()
                            .firstOrNull { it.title == title && it.timerMinutes == minutes }
                        val template = existing ?: todoRepository.createTask(
                            TaskDraft(
                                title = title,
                                notes = "M3 Live Updates 调试计时",
                                triggerType = TriggerType.TIMER,
                                timerMinutes = minutes,
                                ackMode = AckMode.CONFIRM,
                            ),
                        )
                        val started = todoRepository.startTimer(template.id)
                        val liveStatus = timerLiveUpdateController.syncLiveTimerState()
                        widgetUpdater.updateAllWidgets()
                        Log.i(
                            TAG,
                            "DEBUG_START_LIVE_TIMER_RESULT taskId=${template.id} occId=${started?.id} " +
                                "minutes=$minutes title=\"$title\" active=${liveStatus.active} " +
                                "activeCount=${liveStatus.activeCount} fgs=${liveStatus.usedForegroundService} " +
                                "canPostPromotedNotifications=${liveStatus.canPostPromoted} api=${Build.VERSION.SDK_INT}",
                        )
                    } catch (t: Throwable) {
                        Log.e(TAG, "DEBUG_START_LIVE_TIMER_ERROR err=${t.message}", t)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_DEBUG_EXTEND_LIVE_TIMER -> {
                val minutes = intent.getIntExtra(EXTRA_MINUTES, 10).coerceAtLeast(1)
                val requestedOccId = intent.getStringExtra(EXTRA_OCCURRENCE_ID)?.trim()?.ifBlank { null }
                val pendingResult = goAsync()
                appScope.launch {
                    try {
                        val occId = requestedOccId
                            ?: todoRepository.getActiveTimersSnapshot().firstOrNull()?.occurrence?.id
                        if (occId == null) {
                            Log.w(TAG, "DEBUG_EXTEND_LIVE_TIMER_NONE no active timers")
                            return@launch
                        }
                        val extended = todoRepository.extendMinutes(occId, minutes)
                        val liveStatus = timerLiveUpdateController.syncLiveTimerState()
                        widgetUpdater.updateAllWidgets()
                        if (syncEngine.isPaired()) {
                            withTimeoutOrNull(4_000L) {
                                syncEngine.syncNow("debug_extend_timer")
                            }
                        }
                        Log.i(
                            TAG,
                            "DEBUG_EXTEND_LIVE_TIMER_RESULT occId=$occId minutes=$minutes " +
                                "scheduledAt=${extended?.scheduledAtMs} snoozeUntil=${extended?.snoozeUntilMs} " +
                                "nextFire=${extended?.nextFireAtMs} active=${liveStatus.active} fgs=${liveStatus.usedForegroundService}",
                        )
                    } catch (t: Throwable) {
                        Log.e(TAG, "DEBUG_EXTEND_LIVE_TIMER_ERROR err=${t.message}", t)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_DEBUG_SKIP_LIVE_TIMER -> {
                val requestedOccId = intent.getStringExtra(EXTRA_OCCURRENCE_ID)?.trim()?.ifBlank { null }
                val pendingResult = goAsync()
                appScope.launch {
                    try {
                        val occId = requestedOccId
                            ?: todoRepository.getActiveTimersSnapshot().firstOrNull()?.occurrence?.id
                        if (occId == null) {
                            Log.w(TAG, "DEBUG_SKIP_LIVE_TIMER_NONE no active timers")
                            return@launch
                        }
                        val skipped = todoRepository.markSkipped(occId)
                        val liveStatus = timerLiveUpdateController.syncLiveTimerState()
                        widgetUpdater.updateAllWidgets()
                        if (syncEngine.isPaired()) {
                            withTimeoutOrNull(4_000L) {
                                syncEngine.syncNow("debug_skip_timer")
                            }
                        }
                        Log.i(
                            TAG,
                            "DEBUG_SKIP_LIVE_TIMER_RESULT occId=$occId state=${skipped?.state?.wireName} " +
                                "active=${liveStatus.active} activeCount=${liveStatus.activeCount}",
                        )
                    } catch (t: Throwable) {
                        Log.e(TAG, "DEBUG_SKIP_LIVE_TIMER_ERROR err=${t.message}", t)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }

    companion object {
        const val TAG = "TodoM3Debug"
        const val ACTION_DEBUG_CALENDAR_SYNC = "com.todoassistant.DEBUG_CALENDAR_SYNC"
        const val ACTION_DEBUG_MISSED_SUMMARY = "com.todoassistant.DEBUG_MISSED_SUMMARY"
        const val ACTION_DEBUG_START_LIVE_TIMER = "com.todoassistant.DEBUG_START_LIVE_TIMER"
        const val ACTION_DEBUG_EXTEND_LIVE_TIMER = "com.todoassistant.DEBUG_EXTEND_LIVE_TIMER"
        const val ACTION_DEBUG_SKIP_LIVE_TIMER = "com.todoassistant.DEBUG_SKIP_LIVE_TIMER"
        const val EXTRA_MINUTES = "minutes"
        const val EXTRA_TITLE = "title"
        const val EXTRA_OCCURRENCE_ID = "occurrence_id"
    }
}
