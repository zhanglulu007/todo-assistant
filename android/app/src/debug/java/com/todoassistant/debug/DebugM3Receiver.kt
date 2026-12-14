package com.todoassistant.debug

import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import com.todoassistant.R
import com.todoassistant.calendar.CalendarSyncManager
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TaskDraft
import com.todoassistant.data.TodoRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.presentation.ChronoSpec
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.domain.presentation.PresentationAction
import com.todoassistant.domain.presentation.PresentationActionKind
import com.todoassistant.domain.presentation.PresentationIcon
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.domain.presentation.PresentationModel
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.platform.hyperos.HyperIslandActionSpec
import com.todoassistant.platform.hyperos.HyperIslandParamBuilder
import com.todoassistant.platform.hyperos.HyperIslandScene
import com.todoassistant.platform.hyperos.HyperIslandSupport
import com.todoassistant.platform.hyperos.shizuku.ShizukuAvailability
import com.todoassistant.platform.hyperos.shizuku.XmsfFirewallController
import com.todoassistant.reminder.MissedSummaryScheduler
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.reminder.notify.NotificationChannelRegistry
import com.todoassistant.reminder.notify.ReminderNotifier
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
    lateinit var shizukuAvailability: ShizukuAvailability

    @Inject
    lateinit var xmsfFirewallController: XmsfFirewallController

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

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

            ACTION_DEBUG_HYPER_ISLAND_SPIKE -> {
                val op = intent.getStringExtra("op")?.trim()?.lowercase() ?: "post"
                val minutes = intent.getIntExtra(EXTRA_MINUTES, 15).coerceAtLeast(1)
                val progressPct = intent.getIntExtra("progress", 35).coerceIn(0, 100)
                val withPromoted = intent.getBooleanExtra("withPromoted", false)
                val title = intent.getStringExtra(EXTRA_TITLE)?.trim()?.ifBlank { null } ?: "超级岛实测倒计时"
                val nm = context.getSystemService(NotificationManager::class.java)
                val spikeNotifId = 900_777

                HyperIslandSupport.clearCache()
                val cap = HyperIslandSupport.inspect(context, forceRefresh = true)
                val shizuku = shizukuAvailability.refresh()

                if (op == "cancel") {
                    nm.cancel(spikeNotifId)
                    Log.i(
                        TAG,
                        "HYPER_SPIKE_CANCEL proto=${cap.protocolVersion} supportIsland=${cap.supportDynamicIsland} " +
                            "canShowFocus=${cap.canShowFocus} shizuku=${shizuku.state}",
                    )
                    return
                }

                NotificationChannelRegistry.ensureChannels(context)
                val nowMs = System.currentTimeMillis()
                val totalMs = minutes * 60_000L
                val dueAtMs = nowMs + ((totalMs * (100 - progressPct)) / 100L).coerceAtLeast(15_000L)
                val model = PresentationModel(
                    kind = PresentationKind.TIMER_RUNNING,
                    title = title,
                    subtitle = "预计 ${com.todoassistant.ui.components.TodoFormatting.formatEpochTime(dueAtMs, java.time.ZoneId.systemDefault())} 完成",
                    accent = PresentationAccent.ACCENT,
                    icon = PresentationIcon.TIMER,
                    chronometer = ChronoSpec(baseEpochMs = dueAtMs, countDown = true),
                    progress = progressPct / 100f,
                    actions = listOf(
                        PresentationAction(PresentationActionKind.EXTEND_10M, "+10 分钟", isPrimary = false),
                        PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                    ),
                )
                val openPi = ReminderNotifier.buildOpenTodayPendingIntent(context, spikeNotifId)
                val extras = Bundle()
                val attached = HyperIslandParamBuilder.attachIfSupported(
                    context = context,
                    extras = extras,
                    model = model,
                    scene = HyperIslandScene.TIMER_RUNNING,
                    userEnabled = true,
                    enableFloat = false,
                    nowMs = nowMs,
                    timerTotalMs = totalMs,
                    actions = listOf(
                        HyperIslandActionSpec("+10 分钟", false, openPi, R.drawable.ic_action_extend_clock),
                        HyperIslandActionSpec("完成", true, openPi, R.drawable.ic_action_check),
                    ),
                )
                val builder = Notification.Builder(context, NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2)
                    .setSmallIcon(R.drawable.ic_stat_glass_check)
                    .setColor(0xFF2B42B8.toInt())
                    .setContentTitle(title)
                    .setContentText(model.subtitle)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setUsesChronometer(true)
                    .setChronometerCountDown(true)
                    .setWhen(dueAtMs)
                    .setShowWhen(true)
                    .setCategory(Notification.CATEGORY_PROGRESS)
                    .setContentIntent(openPi)
                if (withPromoted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                    builder.setStyle(Notification.ProgressStyle().setProgress(progressPct * 10))
                    builder.setShortCriticalText("剩${minutes}分")
                    ReminderNotifier.applyPromotedOngoingRequest(builder, extras)
                }
                builder.addExtras(extras)
                nm.notify(spikeNotifId, builder.build())
                val paramLen = extras.getString(HyperIslandParamBuilder.EXTRA_FOCUS_PARAM)?.length ?: 0
                Log.i(
                    TAG,
                    "HYPER_SPIKE_POST op=$op withPromoted=$withPromoted attached=$attached proto=${cap.protocolVersion} " +
                        "supportIsland=${cap.supportDynamicIsland} canShowFocus=${cap.canShowFocus} " +
                        "shizuku=${shizuku.state} paramLen=$paramLen",
                )
            }

            ACTION_DEBUG_SHIZUKU_E2E -> {
                val cmd = intent.getStringExtra("cmd")?.trim()?.lowercase() ?: "status"
                val pendingResult = goAsync()
                appScope.launch {
                    try {
                        shizukuAvailability.start()
                        val snap = shizukuAvailability.refresh()
                        when (cmd) {
                            "status" -> {
                                val xmsf = xmsfFirewallController.inspectStatus()
                                val enabled = preferencesRepository.isHyperIslandEnabled()
                                val liveMode = preferencesRepository.getLiveDisplayMode()
                                Log.i(
                                    TAG,
                                    "SHIZUKU_E2E_STATUS state=${snap.state} uid=${snap.uid} ver=${snap.version} " +
                                        "detail=\"${snap.detail}\" xmsfReachable=${xmsf.reachable} " +
                                        "chain3=${xmsf.chain3Enabled} xmsfAllowed=${xmsf.xmsfAllowed} " +
                                        "xmsfDetail=\"${xmsf.detail}\" hyperEnabled=$enabled liveMode=$liveMode",
                                )
                            }

                            "request_perm" -> {
                                val requested = shizukuAvailability.requestPermission()
                                Log.i(TAG, "SHIZUKU_E2E_REQUEST_PERM state=${snap.state} requested=$requested")
                            }

                            "set_enabled" -> {
                                val enable = intent.getBooleanExtra("enabled", false)
                                preferencesRepository.setHyperIslandEnabled(enable)
                                if (!enable) {
                                    xmsfFirewallController.releaseActiveSessionIfNeeded()
                                }
                                timerLiveUpdateController.syncLiveTimerState()
                                Log.i(TAG, "SHIZUKU_E2E_SET_ENABLED enabled=$enable")
                            }

                            "set_live_mode" -> {
                                val mode = intent.getStringExtra("mode")?.trim()?.lowercase()
                                    ?: DevicePreferencesRepository.LIVE_DISPLAY_MODE_COEXIST
                                preferencesRepository.setLiveDisplayMode(mode)
                                timerLiveUpdateController.syncLiveTimerState()
                                Log.i(TAG, "SHIZUKU_E2E_SET_LIVE_MODE mode=${preferencesRepository.getLiveDisplayMode()}")
                            }

                            "test_timer_cycle" -> {
                                val prevEnabled = preferencesRepository.isHyperIslandEnabled()
                                val testTitle = intent.getStringExtra(EXTRA_TITLE)?.trim()?.ifBlank { null }
                                    ?: "Shizuku实测倒计时"
                                val testMinutes = intent.getIntExtra(EXTRA_MINUTES, 5).coerceAtLeast(1)
                                val holdMs = intent.getLongExtra("holdMs", 2_500L).coerceIn(1_000L, 60_000L)
                                preferencesRepository.setHyperIslandEnabled(true)
                                val tempTask = todoRepository.createTask(
                                    TaskDraft(
                                        title = testTitle,
                                        notes = "Phase 2 E2E",
                                        triggerType = TriggerType.TIMER,
                                        timerMinutes = testMinutes,
                                        ackMode = AckMode.CONFIRM,
                                    ),
                                )
                                val occ = todoRepository.startTimer(tempTask.id)
                                val status1 = timerLiveUpdateController.syncLiveTimerState()
                                val xmsfAfterPost = xmsfFirewallController.inspectStatus()
                                Log.i(
                                    TAG,
                                    "SHIZUKU_E2E_STEP1_START occId=${occ?.id} active=${status1.active} " +
                                        "xmsfAllowed=${xmsfAfterPost.xmsfAllowed} chain3=${xmsfAfterPost.chain3Enabled}",
                                )
                                kotlinx.coroutines.delay(holdMs)

                                if (occ != null) {
                                    todoRepository.extendMinutes(occ.id, 10)
                                    val status2 = timerLiveUpdateController.syncLiveTimerState()
                                    val xmsfAfterUpdate = xmsfFirewallController.inspectStatus()
                                    Log.i(
                                        TAG,
                                        "SHIZUKU_E2E_STEP2_EXTEND occId=${occ.id} active=${status2.active} " +
                                            "xmsfAllowed=${xmsfAfterUpdate.xmsfAllowed} chain3=${xmsfAfterUpdate.chain3Enabled}",
                                    )
                                    kotlinx.coroutines.delay(2_500L)

                                    todoRepository.markSkipped(occ.id)
                                    todoRepository.softDeleteTask(tempTask.id)
                                }
                                val keepEnabled = intent.getBooleanExtra("keepEnabled", prevEnabled)
                                preferencesRepository.setHyperIslandEnabled(keepEnabled)
                                val status3 = timerLiveUpdateController.syncLiveTimerState()
                                val xmsfFinal = xmsfFirewallController.inspectStatus()
                                Log.i(
                                    TAG,
                                    "SHIZUKU_E2E_STEP3_DONE active=${status3.active} keepEnabled=$keepEnabled " +
                                        "xmsfAllowed=${xmsfFinal.xmsfAllowed} chain3=${xmsfFinal.chain3Enabled}",
                                )
                            }

                            "emergency_restore" -> {
                                val status = xmsfFirewallController.emergencyRestoreXmsf()
                                Log.i(
                                    TAG,
                                    "SHIZUKU_E2E_RESTORE reachable=${status.reachable} " +
                                        "chain3=${status.chain3Enabled} xmsfAllowed=${status.xmsfAllowed} " +
                                        "detail=\"${status.detail}\"",
                                )
                            }
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "SHIZUKU_E2E_ERROR cmd=$cmd err=${t.message}", t)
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
        const val ACTION_DEBUG_HYPER_ISLAND_SPIKE = "com.todoassistant.DEBUG_HYPER_ISLAND_SPIKE"
        const val ACTION_DEBUG_SHIZUKU_E2E = "com.todoassistant.DEBUG_SHIZUKU_E2E"
        const val EXTRA_MINUTES = "minutes"
        const val EXTRA_TITLE = "title"
        const val EXTRA_OCCURRENCE_ID = "occurrence_id"
    }
}
