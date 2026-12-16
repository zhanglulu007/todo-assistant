package com.todoassistant.reminder.notify

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.todoassistant.R
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.QuietHoursEngine
import com.todoassistant.domain.Task
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.domain.presentation.PresentationModel
import com.todoassistant.domain.presentation.ReminderPresentation
import com.todoassistant.platform.LiveUpdateDiagnostics
import com.todoassistant.platform.LockscreenPrivacy
import com.todoassistant.platform.ScreenStateTracker
import com.todoassistant.platform.dnd.SystemDndMonitor
import com.todoassistant.platform.hyperos.HyperIslandActionSpec
import com.todoassistant.platform.hyperos.HyperIslandParamBuilder
import com.todoassistant.platform.hyperos.HyperIslandScene
import com.todoassistant.platform.hyperos.HyperIslandSupport
import com.todoassistant.platform.hyperos.shizuku.XmsfBlockStrategy
import com.todoassistant.platform.hyperos.shizuku.XmsfFirewallController
import com.todoassistant.reminder.AlarmConstants
import com.todoassistant.reminder.TimerLiveUpdateStatus
import com.todoassistant.reminder.TimerProgressScheduler
import com.todoassistant.reminder.delivery.DeliveryPlan
import com.todoassistant.reminder.delivery.DeliveryPlanner
import com.todoassistant.reminder.delivery.DeliveryTriggerKind
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * T-B5 / T-B6 / SP-3 (Schemes LA + LO):
 * Unified zero-FGS Live Update timer notifier with:
 * - Compact Super Island capsule `shortCriticalText`: `"剩N分"` / `"<1分"` while running (LA), `"超时"` when overtime (LO).
 * - Cached 72dp circular semantic `largeIcon` (orange hourglass `#FF9500` running, red alarm `#FF3B30` overtime).
 * - 2% minimum progress floor (`20/1000`) so newly-started timers render a clearly visible progress arc.
 * - Minute rollover scheduling for capsule updates + overtime backoff cap (`N2-12`).
 * - 3-tier lockscreen privacy & D17 action authentication.
 */
@Singleton
class TimerNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val todoRepository: TodoRepository,
    private val preferencesRepository: DevicePreferencesRepository,
    private val systemDndMonitor: SystemDndMonitor,
    private val screenStateTracker: ScreenStateTracker,
    private val progressScheduler: TimerProgressScheduler,
    private val liveUpdateDiagnostics: LiveUpdateDiagnostics,
    private val reminderNotifier: ReminderNotifier,
    private val xmsfFirewallController: XmsfFirewallController,
    private val widgetUpdaterProvider: Provider<WidgetUpdater>,
) {
    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val syncMutex = Mutex()
    private val postedTimerIds = LinkedHashSet<Int>()

    @Volatile
    private var lastPostedPathASignature: String? = null

    fun canPostPromotedNotifications(): Boolean =
        liveUpdateDiagnostics.canPostPromotedNotifications()

    /**
     * Re-evaluates the next progress alarm when screen turns OFF/ON without reposting notifications,
     * immediately cancelling 1-minute RTC wakeups on lock and restoring them on unlock.
     */
    suspend fun rescheduleProgressForScreenState(nowMs: Long = System.currentTimeMillis()) = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val activeTimers = todoRepository.getActiveTimersSnapshot()
            if (activeTimers.isEmpty()) {
                progressScheduler.cancel()
                return@withLock
            }
            val liveDisplayMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                preferencesRepository.getLiveDisplayMode()
            } else {
                DevicePreferencesRepository.LIVE_DISPLAY_MODE_CUSTOM
            }
            val usesPromotedCapsule = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
                liveDisplayMode != DevicePreferencesRepository.LIVE_DISPLAY_MODE_CUSTOM
            val canUsePathA = usesPromotedCapsule &&
                preferencesRepository.isHyperIslandEnabled() &&
                HyperIslandSupport.inspect(context).isAvailable &&
                xmsfFirewallController.isAvailable()
            val startedAtMap = todoRepository.getTimerStartedAtMsMap(activeTimers.map { it.occurrence.id })
            val isInteractive = screenStateTracker.isInteractive
            val hasPinnedWidgets = runCatching { widgetUpdaterProvider.get().hasAnyPinnedWidgets() }.getOrDefault(false)
            val needsMinuteWhenInteractive = hasPinnedWidgets || (usesPromotedCapsule && !canUsePathA)
            val plan = computeAggregateStepPlan(
                activeTimers = activeTimers,
                startedAtMap = startedAtMap,
                nowMs = nowMs,
                isScreenInteractive = isInteractive,
                needsMinuteTickWhenInteractive = needsMinuteWhenInteractive,
                canUsePathA = canUsePathA,
            )
            progressScheduler.scheduleNextStep(plan.triggerAtMs, preferExact = plan.preferExact)
        }
    }

    suspend fun sync(
        nowMs: Long = System.currentTimeMillis(),
        alertOccurrenceId: String? = null,
        suppressAlertSound: Boolean = false,
        overtimeDeliveryPlan: com.todoassistant.reminder.delivery.DeliveryPlan? = null,
        isProgressTick: Boolean = false,
    ): TimerLiveUpdateStatus = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            NotificationChannelRegistry.ensureChannels(context)
            notificationManager.cancel(AlarmConstants.TIMER_LIVE_NOTIFICATION_ID)

            val activeTimers = todoRepository.getActiveTimersSnapshot()
            val canPromoted = canPostPromotedNotifications()

            if (activeTimers.isEmpty()) {
                com.todoassistant.reminder.TimerLiveForegroundService.stop(context)
                notificationManager.cancel(NotificationIds.TIMER_LIVE_CAPSULE)
                cancelAllPostedTimers()
                lastPostedPathASignature = null
                progressScheduler.cancel()
                runCatching { xmsfFirewallController.releaseActiveSessionIfNeeded() }
                Log.i(AlarmConstants.LIVE_TIMER_LOG_TAG, "TIMER_SYNC_EMPTY canPromoted=$canPromoted")
                return@withLock TimerLiveUpdateStatus(
                    active = false,
                    activeCount = 0,
                    canPostPromoted = canPromoted,
                    usedForegroundService = false,
                )
            }

            val privacyMode = preferencesRepository.getLockscreenPrivacyMode()
            val liveDisplayMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                preferencesRepository.getLiveDisplayMode()
            } else {
                DevicePreferencesRepository.LIVE_DISPLAY_MODE_CUSTOM
            }
            val isIslandOnlyMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
                liveDisplayMode == DevicePreferencesRepository.LIVE_DISPLAY_MODE_ISLAND_ONLY
            val isNativePromotedMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
                (liveDisplayMode == DevicePreferencesRepository.LIVE_DISPLAY_MODE_NATIVE || isIslandOnlyMode)
            val isCoexistMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
                liveDisplayMode == DevicePreferencesRepository.LIVE_DISPLAY_MODE_COEXIST
            val usesPromotedCapsule = isNativePromotedMode || isCoexistMode
            val hyperIslandEnabled = preferencesRepository.isHyperIslandEnabled()
            val xmsfStrategy = XmsfBlockStrategy.fromWireName(
                preferencesRepository.getHyperIslandShizukuStrategy(),
            )
            val canUsePathA = usesPromotedCapsule &&
                hyperIslandEnabled &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
                HyperIslandSupport.inspect(context).isAvailable &&
                xmsfFirewallController.isAvailable()
            if (!canUsePathA) {
                lastPostedPathASignature = null
                runCatching { xmsfFirewallController.releaseActiveSessionIfNeeded() }
            }
            val quietPolicy = preferencesRepository.getQuietHoursPolicy()
            val dndSnapshot = systemDndMonitor.readSnapshot(nowMs)
            val dndSettings = preferencesRepository.getDndStrategySettings()
            val startedAtMap = todoRepository.getTimerStartedAtMsMap(activeTimers.map { it.occurrence.id })
            val zone = ZoneId.systemDefault()
            val localTz = zone.id

            if (isNativePromotedMode) {
                // Pure native promoted mode pins directly to #1 focus slot & Super Island without an FGS or companion.
                com.todoassistant.reminder.TimerLiveForegroundService.stop(context)
                postedTimerIds.remove(NotificationIds.TIMER_LIVE_FGS)
                notificationManager.cancel(NotificationIds.TIMER_LIVE_CAPSULE)
                postedTimerIds.remove(NotificationIds.TIMER_LIVE_CAPSULE)
            } else if (!isCoexistMode) {
                notificationManager.cancel(NotificationIds.TIMER_LIVE_CAPSULE)
                postedTimerIds.remove(NotificationIds.TIMER_LIVE_CAPSULE)
            }

            val currentNotifIds = LinkedHashSet<Int>()
            var primaryVerified = false
            var primaryUsedFgs = false

            val isInteractive = screenStateTracker.isInteractive
            val hasPinnedWidgets = runCatching { widgetUpdaterProvider.get().hasAnyPinnedWidgets() }.getOrDefault(false)
            val needsMinuteWhenInteractive = hasPinnedWidgets || (usesPromotedCapsule && !canUsePathA)

            activeTimers.forEachIndexed { idx, item ->
                val occ = item.occurrence
                val task = item.task
                val notifId = if (!isNativePromotedMode && idx == 0) {
                    NotificationIds.TIMER_LIVE_FGS
                } else {
                    NotificationIds.occurrenceNotificationId(occ.id)
                }
                currentNotifIds.add(notifId)

                val startedAtMs = startedAtMap[occ.id]
                val model = ReminderPresentation.of(
                    occurrence = occ,
                    task = task,
                    nowMs = nowMs,
                    zone = zone,
                    timerStartedAtMs = startedAtMs,
                )
                val isOvertime = model.kind == PresentationKind.TIMER_OVERTIME
                val effectiveOvertimePlan = if (isOvertime) {
                    if (overtimeDeliveryPlan != null && alertOccurrenceId == occ.id) {
                        overtimeDeliveryPlan
                    } else {
                        val quietSuppressed = QuietHoursEngine.shouldSuppressNotification(
                            nowMs = nowMs,
                            timezone = localTz,
                            ackMode = task.ackMode,
                            isLeadReminder = false,
                            policy = quietPolicy,
                        )
                        val triggerKind = if (task.ackMode == AckMode.ALARM) {
                            DeliveryTriggerKind.TIMER_DONE_ALARM
                        } else {
                            DeliveryTriggerKind.TIMER_DONE_CONFIRM
                        }
                        DeliveryPlanner.plan(
                            kind = triggerKind,
                            ackMode = task.ackMode,
                            appQuietHoursSuppressed = quietSuppressed,
                            dnd = dndSnapshot,
                            settings = dndSettings,
                            nowMs = nowMs,
                        )
                    }
                } else {
                    null
                }
                val shouldAlert = isOvertime &&
                    (alertOccurrenceId == occ.id) &&
                    !suppressAlertSound &&
                    effectiveOvertimePlan?.suppressChannelSound != true

                val dueForTotal = occ.snoozeUntilMs ?: occ.scheduledAtMs ?: nowMs
                val timerTotalMs = startedAtMs?.let { (dueForTotal - it).coerceAtLeast(1_000L) }
                    ?: task.timerMinutes?.let { it * 60_000L }

                val postedNotification: Notification? = if (isNativePromotedMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                    if (canUsePathA && idx == 0) {
                        val pathASig = buildPathASignature(
                            notifId = notifId,
                            occurrenceId = occ.id,
                            title = task.title,
                            dueAtMs = dueForTotal,
                            isOvertime = isOvertime,
                            privacyMode = privacyMode,
                            liveDisplayMode = liveDisplayMode,
                            totalActiveCount = activeTimers.size,
                            shouldAlert = shouldAlert,
                        )
                        if (shouldSkipPathARepost(
                                isProgressTick = isProgressTick,
                                shouldAlert = shouldAlert,
                                isOvertime = isOvertime,
                                previousSignature = lastPostedPathASignature,
                                currentSignature = pathASig,
                                isCurrentlyPosted = isNotificationActive(notifId),
                            )
                        ) {
                            postedTimerIds.add(notifId)
                            primaryVerified = true
                            Log.d(AlarmConstants.LIVE_TIMER_LOG_TAG, "TIMER_PATH_A_TICK_SKIPPED occId=${occ.id}")
                            null
                        } else {
                            val outcome = xmsfFirewallController.postWithGuard(
                                strategy = xmsfStrategy,
                                postWithParamV2 = {
                                    val n = buildPromotedTimerNotification(
                                        item = item,
                                        model = model,
                                        nowMs = nowMs,
                                        timerTotalMs = timerTotalMs,
                                        isOvertime = isOvertime,
                                        shouldAlert = shouldAlert,
                                        privacyMode = privacyMode,
                                        attachHyperIslandParam = true,
                                        openOverlayOnTap = !isIslandOnlyMode,
                                        zone = zone,
                                        overtimeDeliveryPlan = effectiveOvertimePlan,
                                    )
                                    notificationManager.notify(notifId, n)
                                    n
                                },
                                postFallbackPathB = {
                                    val n = buildPromotedTimerNotification(
                                        item = item,
                                        model = model,
                                        nowMs = nowMs,
                                        timerTotalMs = timerTotalMs,
                                        isOvertime = isOvertime,
                                        shouldAlert = shouldAlert,
                                        privacyMode = privacyMode,
                                        attachHyperIslandParam = false,
                                        openOverlayOnTap = !isIslandOnlyMode,
                                        zone = zone,
                                        overtimeDeliveryPlan = effectiveOvertimePlan,
                                    )
                                    notificationManager.notify(notifId, n)
                                    n
                                },
                            )
                            Log.i(
                                AlarmConstants.LIVE_TIMER_LOG_TAG,
                                "TIMER_PATH_A occId=${occ.id} usedShizuku=${outcome.usedShizukuFirewall} err=${outcome.error}",
                            )
                            postedTimerIds.add(notifId)
                            lastPostedPathASignature = if (outcome.usedShizukuFirewall) pathASig else null
                            outcome.result
                        }
                    } else {
                        val n = buildPromotedTimerNotification(
                            item = item,
                            model = model,
                            nowMs = nowMs,
                            timerTotalMs = timerTotalMs,
                            isOvertime = isOvertime,
                            shouldAlert = shouldAlert,
                            privacyMode = privacyMode,
                            attachHyperIslandParam = false,
                            openOverlayOnTap = !isIslandOnlyMode,
                            zone = zone,
                            overtimeDeliveryPlan = effectiveOvertimePlan,
                        )
                        runCatching {
                            notificationManager.notify(notifId, n)
                            postedTimerIds.add(notifId)
                        }.onFailure { err ->
                            Log.e(
                                AlarmConstants.LIVE_TIMER_LOG_TAG,
                                "TIMER_NOTIFY_FAILED occId=${occ.id} err=${err.message}",
                                err,
                            )
                        }
                        n
                    }
                } else {
                    val n = buildCustomTimerNotification(
                        item = item,
                        model = model,
                        nowMs = nowMs,
                        isOvertime = isOvertime,
                        shouldAlert = shouldAlert,
                        privacyMode = privacyMode,
                        zone = zone,
                        overtimeDeliveryPlan = effectiveOvertimePlan,
                    )
                    runCatching {
                        if (idx == 0) {
                            val fgsOk = com.todoassistant.reminder.TimerLiveForegroundService.startOrUpdate(context, n)
                            primaryUsedFgs = fgsOk
                            if (!fgsOk) {
                                notificationManager.notify(notifId, n)
                            }
                            val legacyId = NotificationIds.occurrenceNotificationId(occ.id)
                            if (legacyId != notifId) {
                                notificationManager.cancel(legacyId)
                                postedTimerIds.remove(legacyId)
                            }
                        } else {
                            notificationManager.notify(notifId, n)
                        }
                        postedTimerIds.add(notifId)
                    }.onFailure { err ->
                        Log.e(
                            AlarmConstants.LIVE_TIMER_LOG_TAG,
                            "TIMER_NOTIFY_FAILED occId=${occ.id} err=${err.message}",
                            err,
                        )
                    }
                    n
                }

                // Coexist mode: post ONE promoted Super Island companion for the primary timer
                // (8-segment glass gradient + hollow ring tracker + quick actions + floating card tap)
                // alongside the custom shade card(s).
                if (idx == 0 && isCoexistMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                    currentNotifIds.add(NotificationIds.TIMER_LIVE_CAPSULE)
                    val capsuleNotif: Notification? = if (canUsePathA) {
                        val pathASig = buildPathASignature(
                            notifId = NotificationIds.TIMER_LIVE_CAPSULE,
                            occurrenceId = occ.id,
                            title = task.title,
                            dueAtMs = dueForTotal,
                            isOvertime = isOvertime,
                            privacyMode = privacyMode,
                            liveDisplayMode = liveDisplayMode,
                            totalActiveCount = activeTimers.size,
                            shouldAlert = false,
                        )
                        if (shouldSkipPathARepost(
                                isProgressTick = isProgressTick,
                                shouldAlert = false,
                                isOvertime = isOvertime,
                                previousSignature = lastPostedPathASignature,
                                currentSignature = pathASig,
                                isCurrentlyPosted = isNotificationActive(NotificationIds.TIMER_LIVE_CAPSULE),
                            )
                        ) {
                            postedTimerIds.add(NotificationIds.TIMER_LIVE_CAPSULE)
                            primaryVerified = true
                            Log.d(AlarmConstants.LIVE_TIMER_LOG_TAG, "TIMER_CAPSULE_PATH_A_TICK_SKIPPED occId=${occ.id}")
                            null
                        } else {
                            val outcome = xmsfFirewallController.postWithGuard(
                                strategy = xmsfStrategy,
                                postWithParamV2 = {
                                    val n = buildCompactPromotedCapsuleNotification(
                                        item = item,
                                        model = model,
                                        totalActiveCount = activeTimers.size,
                                        nowMs = nowMs,
                                        timerTotalMs = timerTotalMs,
                                        isOvertime = isOvertime,
                                        privacyMode = privacyMode,
                                        attachHyperIslandParam = true,
                                        zone = zone,
                                    )
                                    notificationManager.notify(NotificationIds.TIMER_LIVE_CAPSULE, n)
                                    n
                                },
                                postFallbackPathB = {
                                    val n = buildCompactPromotedCapsuleNotification(
                                        item = item,
                                        model = model,
                                        totalActiveCount = activeTimers.size,
                                        nowMs = nowMs,
                                        timerTotalMs = timerTotalMs,
                                        isOvertime = isOvertime,
                                        privacyMode = privacyMode,
                                        attachHyperIslandParam = false,
                                        zone = zone,
                                    )
                                    notificationManager.notify(NotificationIds.TIMER_LIVE_CAPSULE, n)
                                    n
                                },
                            )
                            Log.i(
                                AlarmConstants.LIVE_TIMER_LOG_TAG,
                                "TIMER_CAPSULE_PATH_A occId=${occ.id} usedShizuku=${outcome.usedShizukuFirewall} err=${outcome.error}",
                            )
                            postedTimerIds.add(NotificationIds.TIMER_LIVE_CAPSULE)
                            lastPostedPathASignature = if (outcome.usedShizukuFirewall) pathASig else null
                            outcome.result
                        }
                    } else {
                        val n = buildCompactPromotedCapsuleNotification(
                            item = item,
                            model = model,
                            totalActiveCount = activeTimers.size,
                            nowMs = nowMs,
                            timerTotalMs = timerTotalMs,
                            isOvertime = isOvertime,
                            privacyMode = privacyMode,
                            attachHyperIslandParam = false,
                            zone = zone,
                        )
                        runCatching {
                            notificationManager.notify(NotificationIds.TIMER_LIVE_CAPSULE, n)
                            postedTimerIds.add(NotificationIds.TIMER_LIVE_CAPSULE)
                        }.onFailure { err ->
                            Log.w(AlarmConstants.LIVE_TIMER_LOG_TAG, "TIMER_CAPSULE_NOTIFY_FAILED err=${err.message}")
                        }
                        n
                    }
                    if (!primaryVerified && capsuleNotif != null) {
                        primaryVerified = true
                        liveUpdateDiagnostics.verifyPostedNotification(NotificationIds.TIMER_LIVE_CAPSULE, capsuleNotif)
                    }
                } else if (idx == 0 && !primaryVerified && postedNotification != null) {
                    primaryVerified = true
                    liveUpdateDiagnostics.verifyPostedNotification(notifId, postedNotification)
                }
            }

            val staleIds = postedTimerIds.filter { it !in currentNotifIds }
            for (staleId in staleIds) {
                notificationManager.cancel(staleId)
                postedTimerIds.remove(staleId)
            }
            runCatching {
                notificationManager.activeNotifications.forEach { sbn ->
                    if (sbn.id == NotificationIds.ALARM_LIVE_CAPSULE) return@forEach
                    val ch = sbn.notification.channelId
                    val isOngoing = (sbn.notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
                    val isStaleTimerCard = ch == NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2 ||
                        (ch == NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2 && isOngoing) ||
                        (ch == NotificationChannelRegistry.CHANNEL_QUIET_V2 && isOngoing && sbn.id in postedTimerIds)
                    if (isStaleTimerCard && sbn.id !in currentNotifIds) {
                        notificationManager.cancel(sbn.id)
                    }
                }
            }

            val stepPlan = computeAggregateStepPlan(
                activeTimers = activeTimers,
                startedAtMap = startedAtMap,
                nowMs = nowMs,
                isScreenInteractive = isInteractive,
                needsMinuteTickWhenInteractive = needsMinuteWhenInteractive,
                canUsePathA = canUsePathA,
            )
            progressScheduler.scheduleNextStep(stepPlan.triggerAtMs, preferExact = stepPlan.preferExact)

            val primary = activeTimers.first()
            Log.i(
                AlarmConstants.LIVE_TIMER_LOG_TAG,
                "TIMER_SYNC_OK count=${activeTimers.size} primary=${primary.occurrence.id} canPromoted=$canPromoted interactive=$isInteractive nextStep=${stepPlan.triggerAtMs} exact=${stepPlan.preferExact}",
            )
            TimerLiveUpdateStatus(
                active = true,
                primaryOccurrenceId = primary.occurrence.id,
                primaryTitle = primary.task.title,
                activeCount = activeTimers.size,
                canPostPromoted = canPromoted,
                usedForegroundService = primaryUsedFgs,
            )
        }
    }

    /**
     * Decision D3: When a NOTIFY timer auto-completes on due, cancel its live card and post either
     * a single-card quiet digest entry (when silent/DND) or a one-shot auto-cancel "已结束" notification.
     */
    suspend fun showTimerAutoCompleted(
        occurrence: Occurrence,
        task: Task,
        completedAtMs: Long,
        silentQuietDelivery: Boolean = false,
        mergeIntoNotifiedDigest: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        NotificationChannelRegistry.ensureChannels(context)
        val notifId = NotificationIds.occurrenceNotificationId(occurrence.id)
        val privacyMode = preferencesRepository.getLockscreenPrivacyMode()

        if (mergeIntoNotifiedDigest || silentQuietDelivery) {
            notificationManager.cancel(notifId)
            postedTimerIds.remove(notifId)
            reminderNotifier.postOrUpdateNotifiedDigest(
                entry = NotifiedDigestEntry(
                    occurrenceId = occurrence.id,
                    taskId = task.id,
                    title = "${task.title} · 已结束",
                    subtitle = "${task.timerMinutes ?: 0} 分钟计时已完成",
                    timezone = task.timezone,
                    firedAtMs = completedAtMs,
                ),
                channelId = NotificationChannelRegistry.CHANNEL_QUIET_V2,
                category = NotificationCompat.CATEGORY_EVENT,
                isSilent = true,
                subTextBadge = if (silentQuietDelivery) "静默完成" else null,
                privacyMode = privacyMode,
            )
            return@withContext
        }

        val completedClock = TodoFormatting.formatEpochTime(completedAtMs, ZoneId.systemDefault())
        val doneTitle = "${task.title} · 已结束"
        val doneBody = "${task.timerMinutes ?: 0}分钟计时已完成"
        val contentPi = ReminderNotifier.buildDeepLinkOccurrenceIntent(context, occurrence.id)
        val cards = NotificationCardRenderer.buildReminderCard(
            context = context,
            theme = NotifCardTheme.GREEN,
            iconRes = R.drawable.ic_stat_timer,
            headerText = "计时完成 · $completedClock",
            badgeText = "已结束",
            title = task.title,
            body = doneBody,
            actions = listOf(
                NotifCardAction(
                    label = "查看",
                    pendingIntent = contentPi,
                    style = NotifButtonStyle.SECONDARY,
                ),
            ),
        )
        val builder = NotificationCompat.Builder(context, NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2)
            .setSmallIcon(R.drawable.ic_stat_timer)
            .setColor(ReminderNotifier.accentColorInt(PresentationAccent.SUCCESS))
            .setContentTitle(doneTitle)
            .setContentText(doneBody)
            .setWhen(completedAtMs)
            .setShowWhen(true)
            .setOngoing(false)
            .setAutoCancel(true)
            .setSilent(false)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(contentPi)
        NotificationCardRenderer.applyCustomCard(builder, cards, enableHeadsUp = true)

        ReminderNotifier.applyPrivacy(
            context = context,
            builder = builder,
            privacyMode = privacyMode,
            kind = PresentationKind.DONE,
            timeEpochMs = completedAtMs,
            isTimer = false,
            chronoBaseMs = null,
            channelId = NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2,
            smallIconRes = R.drawable.ic_stat_timer,
            largeIconBitmap = null,
        )

        runCatching {
            notificationManager.notify(notifId, builder.build())
            postedTimerIds.remove(notifId)
            Log.i(AlarmConstants.LIVE_TIMER_LOG_TAG, "TIMER_AUTO_DONE_NOTIFIED occId=${occurrence.id} quiet=false")
        }
    }

    private fun isNotificationActive(notifId: Int): Boolean =
        runCatching { notificationManager.activeNotifications.any { it.id == notifId } }.getOrDefault(false)

    private fun computeAggregateStepPlan(
        activeTimers: List<OccurrenceWithTask>,
        startedAtMap: Map<String, Long>,
        nowMs: Long,
        isScreenInteractive: Boolean,
        needsMinuteTickWhenInteractive: Boolean,
        canUsePathA: Boolean,
    ): com.todoassistant.reminder.TimerStepPlan {
        var earliestAt: Long? = null
        var earliestExact = false
        for (item in activeTimers) {
            val occ = item.occurrence
            val task = item.task
            val due = occ.snoozeUntilMs ?: occ.scheduledAtMs ?: nowMs
            val isOvertime = due <= nowMs
            val effectiveStart = startedAtMap[occ.id] ?: (due - ((task.timerMinutes ?: 1) * 60_000L))
            val plan = TimerProgressScheduler.computeNextSchedulePlan(
                isScreenInteractive = isScreenInteractive,
                needsMinuteTickWhenInteractive = needsMinuteTickWhenInteractive,
                usesPathANativeChronometer = canUsePathA,
                startedAtMs = effectiveStart,
                dueAtMs = due,
                nowMs = nowMs,
                isOvertime = isOvertime,
            )
            val candidate = plan.triggerAtMs ?: continue
            if (earliestAt == null || candidate < earliestAt || (candidate == earliestAt && plan.preferExact)) {
                earliestAt = candidate
                earliestExact = plan.preferExact
            }
        }
        return com.todoassistant.reminder.TimerStepPlan(earliestAt, earliestExact)
    }

    private fun cancelAllPostedTimers() {
        notificationManager.cancel(NotificationIds.TIMER_LIVE_CAPSULE)
        for (id in postedTimerIds.toList()) {
            notificationManager.cancel(id)
        }
        postedTimerIds.clear()
        runCatching {
            notificationManager.activeNotifications.forEach { sbn ->
                if (sbn.id == NotificationIds.ALARM_LIVE_CAPSULE) return@forEach
                val ch = sbn.notification.channelId
                val isOngoing = (sbn.notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
                if (ch == NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2 ||
                    (ch == NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2 && isOngoing)
                ) {
                    notificationManager.cancel(sbn.id)
                }
            }
        }
    }

    /**
     * Android 16+ / HyperOS 4 Super Island companion for Coexist mode:
     * drives Status Bar Capsule / HyperOS punch-hole Super Island while opening the in-app
     * occurrence detail directly on tap (without popping a duplicate [IslandOverlayActivity]),
     * and stays silent so overtime alerts never double-ring alongside the 1:1 custom shade card.
     */
    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun buildCompactPromotedCapsuleNotification(
        item: OccurrenceWithTask,
        model: PresentationModel,
        totalActiveCount: Int,
        nowMs: Long,
        timerTotalMs: Long?,
        isOvertime: Boolean,
        privacyMode: String,
        attachHyperIslandParam: Boolean,
        zone: ZoneId,
    ): Notification {
        val occ = item.occurrence
        val task = item.task
        val chrono = model.chronometer
        val dueAtMs = chrono?.baseEpochMs ?: occ.snoozeUntilMs ?: occ.scheduledAtMs ?: nowMs
        val remainingMs = (dueAtMs - nowMs).coerceAtLeast(0L)
        val rawPermille = ((model.progress ?: if (isOvertime) 1f else 0f) * PROGRESS_MAX)
            .toInt()
            .coerceIn(0, PROGRESS_MAX)
        val progressPermille = if (isOvertime) PROGRESS_MAX else rawPermille.coerceAtLeast(MIN_PROMOTED_PROGRESS_PERMILLE)
        val endClock = TodoFormatting.formatEpochTime(dueAtMs, zone)
        val titleText = formatIslandTitle(task.title, totalActiveCount)
        val bodyText = when {
            isOvertime && totalActiveCount > 1 -> "已超时 · 共 $totalActiveCount 个计时"
            isOvertime -> "已超时 · 原定 $endClock"
            totalActiveCount > 1 -> "共 $totalActiveCount 个计时 · 预计 $endClock 完成"
            else -> "预计 $endClock 完成"
        }
        val capsuleText = if (isOvertime) OVERTIME_CAPSULE_TEXT else formatRunningCapsuleText(remainingMs)
        val contentPi = ReminderNotifier.buildDeepLinkOccurrenceIntent(context, occ.id)
        val accentInt = if (isOvertime) APPLE_RED_COLOR else GLASS_SAPPHIRE_COLOR
        val iconRes = if (isOvertime) R.drawable.ic_stat_alarm else R.drawable.ic_stat_glass_check
        val publicCircleIcon = if (isOvertime) {
            NotificationIconCache.redAlarmCircleIcon(context)
        } else {
            NotificationIconCache.orangeTimerCircleIcon(context)
        }
        val progressStyle = buildSegmentedMinimalTimerProgressStyle(progressPermille, isOvertime)
        val extras = Bundle()
        val hyperParamAttached = if (attachHyperIslandParam) {
            HyperIslandParamBuilder.attachIfSupported(
                context = context,
                extras = extras,
                model = model,
                scene = if (isOvertime) HyperIslandScene.TIMER_OVERTIME else HyperIslandScene.TIMER_RUNNING,
                userEnabled = true,
                enableFloat = false,
                contentOverride = bodyText,
                nowMs = nowMs,
                timerTotalMs = timerTotalMs,
                privacyMode = privacyMode,
                actions = buildHyperIslandActions(occ, task, model, privacyMode),
                // In Coexist mode the custom 3-row '05 琉璃叠卡' notification already lives in the shade;
                // hide the duplicate Focus row while keeping the punch-hole Super Island capsule active.
                showNotificationInShade = false,
            )
        } else {
            false
        }

        // In Path A Coexist mode (`isShowNotification=false`), post the Super Island companion on
        // CHANNEL_QUIET_V2 (IMPORTANCE_LOW, Silent section) while the 1:1 custom 05 Glass card stays
        // on CHANNEL_TIMER_LIVE_V2 (Alerting section), preventing HyperOS's GroupHelper from
        // auto-bundling both into `g:Aggregate_AlertingSection` and triggering a delayed re-auth.
        val capsuleChannelId = if (hyperParamAttached) {
            NotificationChannelRegistry.CHANNEL_QUIET_V2
        } else {
            NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2
        }
        val builder = Notification.Builder(context, capsuleChannelId)
            .setSmallIcon(iconRes)
            .setColor(accentInt)
            .setContentTitle(titleText)
            .setContentText(bodyText)
            .setGroup(GROUP_KEY_TIMER_ISLAND)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(true)
            .setChronometerCountDown(!isOvertime)
            .setWhen(dueAtMs)
            .setShowWhen(true)
            .setSortKey(if (isOvertime) "0" else "1")
            .setCategory(if (isOvertime) Notification.CATEGORY_ALARM else Notification.CATEGORY_PROGRESS)
            .setContentIntent(contentPi)
        // Path A (HyperOS param_v2) vs Path B (Android 16/17 Promoted Live Update):
        // Real-device Spike on Xiaomi 15 (HyperOS 4) confirmed that setting FLAG_PROMOTED_ONGOING +
        // ProgressStyle causes SystemUI's LiveUpdate converter to overwrite `miui.focus.param` with
        // generic `miui.focus.pic_liveupdate`. Keep Path A & Path B mutually exclusive!
        if (!hyperParamAttached) {
            builder
                .setStyle(progressStyle)
                .setShortCriticalText(capsuleText)
            ReminderNotifier.applyPromotedOngoingRequest(builder, extras)
        }
        builder.addExtras(extras)
        addPromotedTimerActions(builder, occ, task, model, isOvertime, privacyMode)

        ReminderNotifier.applyPlatformPrivacy(
            context = context,
            builder = builder,
            privacyMode = privacyMode,
            kind = if (isOvertime) PresentationKind.TIMER_OVERTIME else PresentationKind.TIMER_RUNNING,
            timeEpochMs = dueAtMs,
            isTimer = true,
            chronoBaseMs = dueAtMs,
            chronoCountDown = !isOvertime,
            channelId = capsuleChannelId,
            smallIconRes = iconRes,
            largeIcon = publicCircleIcon,
        )
        return builder.build()
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun buildPromotedTimerNotification(
        item: OccurrenceWithTask,
        model: PresentationModel,
        nowMs: Long,
        timerTotalMs: Long?,
        isOvertime: Boolean,
        shouldAlert: Boolean,
        privacyMode: String,
        attachHyperIslandParam: Boolean,
        openOverlayOnTap: Boolean,
        zone: ZoneId,
        overtimeDeliveryPlan: DeliveryPlan? = null,
    ): Notification {
        val occ = item.occurrence
        val task = item.task
        val channelId = resolveTimerChannelId(isOvertime, overtimeDeliveryPlan)
        val category = if (isOvertime) {
            overtimeDeliveryPlan?.category ?: Notification.CATEGORY_ALARM
        } else {
            Notification.CATEGORY_PROGRESS
        }
        val chrono = model.chronometer
        val dueAtMs = chrono?.baseEpochMs ?: occ.snoozeUntilMs ?: occ.scheduledAtMs ?: nowMs
        val remainingMs = (dueAtMs - nowMs).coerceAtLeast(0L)
        val rawPermille = ((model.progress ?: if (isOvertime) 1f else 0f) * PROGRESS_MAX)
            .toInt()
            .coerceIn(0, PROGRESS_MAX)
        val progressPermille = if (isOvertime) PROGRESS_MAX else rawPermille.coerceAtLeast(MIN_PROMOTED_PROGRESS_PERMILLE)

        val endClock = TodoFormatting.formatEpochTime(dueAtMs, zone)
        val dndBadge = if (isOvertime) overtimeDeliveryPlan?.subTextBadge?.takeIf { it.isNotBlank() } else null
        val promotedBodyText = when {
            isOvertime && dndBadge != null -> "已超时 · 原定 $endClock · $dndBadge"
            isOvertime -> "已超时 · 原定 $endClock"
            else -> "预计 $endClock 完成"
        }
        val titleText = formatIslandTitle(task.title, totalActiveCount = 1)
        val capsuleText = if (isOvertime) OVERTIME_CAPSULE_TEXT else formatRunningCapsuleText(remainingMs)

        val contentPi = if (openOverlayOnTap) {
            ReminderNotifier.buildIslandOverlayIntent(context, occ.id)
        } else {
            ReminderNotifier.buildDeepLinkOccurrenceIntent(context, occ.id)
        }
        val accentInt = if (isOvertime) APPLE_RED_COLOR else GLASS_SAPPHIRE_COLOR
        val iconRes = if (isOvertime) R.drawable.ic_stat_alarm else R.drawable.ic_stat_glass_check
        val publicCircleIcon = if (isOvertime) {
            NotificationIconCache.redAlarmCircleIcon(context)
        } else {
            NotificationIconCache.orangeTimerCircleIcon(context)
        }
        val progressStyle = buildSegmentedMinimalTimerProgressStyle(progressPermille, isOvertime)

        val extras = Bundle()
        val hyperParamAttached = if (attachHyperIslandParam) {
            HyperIslandParamBuilder.attachIfSupported(
                context = context,
                extras = extras,
                model = model,
                scene = if (isOvertime) HyperIslandScene.TIMER_OVERTIME else HyperIslandScene.TIMER_RUNNING,
                userEnabled = true,
                enableFloat = isOvertime && shouldAlert,
                contentOverride = promotedBodyText,
                nowMs = nowMs,
                timerTotalMs = timerTotalMs,
                privacyMode = privacyMode,
                actions = buildHyperIslandActions(occ, task, model, privacyMode),
                showNotificationInShade = true,
            )
        } else {
            false
        }

        val builder = Notification.Builder(context, channelId)
            .setSmallIcon(iconRes)
            .setColor(accentInt)
            .setContentTitle(titleText)
            .setContentText(promotedBodyText)
            .setGroup(GROUP_KEY_TIMER_ISLAND)
            .setOngoing(true)
            .setOnlyAlertOnce(!shouldAlert)
            .setUsesChronometer(true)
            .setChronometerCountDown(!isOvertime)
            .setWhen(dueAtMs)
            .setShowWhen(true)
            .setSortKey(if (isOvertime) "0" else "1")
            .setCategory(category)
            .setContentIntent(contentPi)
        if (!hyperParamAttached) {
            builder
                .setStyle(progressStyle)
                .setShortCriticalText(capsuleText)
            ReminderNotifier.applyPromotedOngoingRequest(builder, extras)
        }
        builder.addExtras(extras)
        addPromotedTimerActions(builder, occ, task, model, isOvertime, privacyMode)

        ReminderNotifier.applyPlatformPrivacy(
            context = context,
            builder = builder,
            privacyMode = privacyMode,
            kind = if (isOvertime) PresentationKind.TIMER_OVERTIME else PresentationKind.TIMER_RUNNING,
            timeEpochMs = dueAtMs,
            isTimer = true,
            chronoBaseMs = dueAtMs,
            chronoCountDown = !isOvertime,
            channelId = channelId,
            smallIconRes = iconRes,
            largeIcon = publicCircleIcon,
        )
        return builder.build()
    }

    /**
     * Full-thickness 8-segment silky glass gradient (`setStyledByProgress(false)` keeps
     * ALL segments at full ~6.8dp height while staying strictly within AOSP/HyperOS's <= 10 segment
     * & minimum-width layout threshold so segments never collapse to a single Monet fallback bar),
     * paired with a hollow glass ring tracker cursor.
     */
    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun buildSegmentedMinimalTimerProgressStyle(
        progressPermille: Int,
        isOvertime: Boolean,
    ): Notification.ProgressStyle {
        val isDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val segments = buildGlassGradientSegments(
            progressPermille = progressPermille,
            isOvertime = isOvertime,
            isDark = isDark,
        )
        val style = Notification.ProgressStyle()
        segments.forEach { (len, colorInt) ->
            style.addProgressSegment(
                Notification.ProgressStyle.Segment(len).setColor(colorInt),
            )
        }
        return style
            .setProgress(if (isOvertime) PROGRESS_MAX else progressPermille)
            .setStyledByProgress(false)
            .setProgressTrackerIcon(NotificationIconCache.progressTrackerGlassRingIcon(context, isOvertime))
    }

    private fun addPromotedTimerActions(
        builder: Notification.Builder,
        occ: Occurrence,
        task: Task,
        model: PresentationModel,
        isOvertime: Boolean,
        privacyMode: String,
    ) {
        val orderedActions = orderSecondaryThenPrimaryActions(model.actions)
        val totalButtons = orderedActions.size
        orderedActions.forEach { act ->
            val pi = ReminderNotifier.buildPendingIntentForAction(
                context = context,
                occurrenceId = occ.id,
                timezone = task.timezone,
                kind = act.kind,
            ) ?: return@forEach
            val style = when {
                act.isPrimary && isOvertime -> NotifButtonStyle.PRIMARY_RED
                act.isPrimary -> NotifButtonStyle.PRIMARY_BLUE
                else -> NotifButtonStyle.SECONDARY
            }
            val displayLabel = NotificationCardRenderer.formatActionLabel(act.label, totalButtons)
            val styledLabel = ReminderNotifier.stylePromotedActionLabel(context, displayLabel, style)
            val authRequired = LockscreenPrivacy.requiresAuthentication(privacyMode, act.kind)
            val actionIconRes = if (act.isPrimary) {
                R.drawable.ic_action_check
            } else {
                R.drawable.ic_action_extend_clock
            }
            val actionIcon = Icon.createWithResource(context, actionIconRes)
            val actionBuilder = Notification.Action.Builder(actionIcon, styledLabel, pi)
                .setAuthenticationRequired(authRequired)
            // Render crisp line-art icons beside button text on Android 17+,
            // and style the primary "完成" button as a solid filled primary pill.
            if (Build.VERSION.SDK_INT >= 37) {
                actionBuilder.setStyleHint(Notification.Action.STYLE_ICON_AND_TEXT)
                if (act.isPrimary) {
                    actionBuilder.setEmphasisHint(Notification.Action.EMPHASIS_PRIMARY)
                }
            }
            builder.addAction(actionBuilder.build())
        }
    }

    private fun buildHyperIslandActions(
        occ: Occurrence,
        task: Task,
        model: PresentationModel,
        privacyMode: String,
    ): List<HyperIslandActionSpec> {
        val ordered = orderSecondaryThenPrimaryActions(model.actions)
        val total = ordered.size
        return ordered.mapNotNull { act ->
            val pi = ReminderNotifier.buildPendingIntentForAction(
                context = context,
                occurrenceId = occ.id,
                timezone = task.timezone,
                kind = act.kind,
            ) ?: return@mapNotNull null
            HyperIslandActionSpec(
                label = NotificationCardRenderer.formatActionLabel(act.label, total),
                isPrimary = act.isPrimary,
                pendingIntent = pi,
                iconRes = if (act.isPrimary) R.drawable.ic_action_check else R.drawable.ic_action_extend_clock,
                authRequired = LockscreenPrivacy.requiresAuthentication(privacyMode, act.kind),
            )
        }
    }

    private fun formatIslandTitle(
        rawTitle: String,
        totalActiveCount: Int,
    ): String = if (totalActiveCount > 1) "$rawTitle 等${totalActiveCount}个" else rawTitle

    private fun buildCustomTimerNotification(
        item: OccurrenceWithTask,
        model: PresentationModel,
        nowMs: Long,
        isOvertime: Boolean,
        shouldAlert: Boolean,
        privacyMode: String,
        zone: ZoneId,
        overtimeDeliveryPlan: DeliveryPlan? = null,
    ): Notification {
        val occ = item.occurrence
        val task = item.task
        val channelId = resolveTimerChannelId(isOvertime, overtimeDeliveryPlan)
        val category = if (isOvertime) {
            overtimeDeliveryPlan?.category ?: Notification.CATEGORY_ALARM
        } else {
            Notification.CATEGORY_PROGRESS
        }
        val subTextBadge = if (isOvertime) {
            val badge = overtimeDeliveryPlan?.subTextBadge
            if (!badge.isNullOrBlank()) "已超时 · $badge" else "已超时"
        } else {
            null
        }
        val chrono = model.chronometer
        val dueAtMs = chrono?.baseEpochMs ?: occ.snoozeUntilMs ?: occ.scheduledAtMs ?: nowMs
        val rawPermille = ((model.progress ?: if (isOvertime) 1f else 0f) * PROGRESS_MAX)
            .toInt()
            .coerceIn(0, PROGRESS_MAX)
        // N2-04: 2% minimum progress floor so freshly started timers have a clearly visible bar
        val progressPermille = if (isOvertime) PROGRESS_MAX else rawPermille.coerceAtLeast(MIN_RUNNING_PROGRESS_PERMILLE)

        val endClock = TodoFormatting.formatEpochTime(dueAtMs, zone)
        val liveBodyText = if (isOvertime) {
            "已超时 · 原定 $endClock"
        } else {
            "预计 $endClock 完成"
        }
        val headerText = if (isOvertime) {
            "已超时"
        } else {
            "倒计时"
        }
        val badgeText = if (isOvertime) {
            subTextBadge ?: "已超时"
        } else {
            "倒计时"
        }

        val contentPi = ReminderNotifier.buildDeepLinkOccurrenceIntent(context, occ.id)
        val accentInt = if (isOvertime) APPLE_RED_COLOR else GLASS_SAPPHIRE_COLOR
        val iconRes = if (isOvertime) R.drawable.ic_stat_alarm else R.drawable.ic_stat_glass_check

        val cardActions = buildTimerCardActions(
            occurrenceId = occ.id,
            timezone = task.timezone,
            isOvertime = isOvertime,
            actions = model.actions,
        )
        val cards = NotificationCardRenderer.buildTimerCard(
            context = context,
            title = task.title,
            headerText = headerText,
            subtitle = liveBodyText,
            badgeText = badgeText,
            dueAtMs = dueAtMs,
            nowMs = nowMs,
            isOvertime = isOvertime,
            progressPermille = progressPermille,
            actions = cardActions,
        )

        // Rich custom RemoteViews shade card rendered directly on the main shade via TimerLiveForegroundService
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(iconRes)
            .setColor(accentInt)
            .setContentTitle(task.title)
            .setContentText(liveBodyText)
            .setGroup("$GROUP_KEY_TIMER_CARD_PREFIX${occ.id}")
            .setOngoing(true)
            .setOnlyAlertOnce(!shouldAlert)
            .setUsesChronometer(true)
            .setChronometerCountDown(!isOvertime)
            .setWhen(dueAtMs)
            .setShowWhen(true)
            .setSortKey(if (isOvertime) "0" else "1")
            .setCategory(category)
            .setPriority(if (isOvertime) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(contentPi)
        NotificationCardRenderer.applyCustomCard(builder, cards, enableHeadsUp = isOvertime)
        if (!subTextBadge.isNullOrBlank()) {
            builder.setSubText(subTextBadge)
        }

        ReminderNotifier.applyPrivacy(
            context = context,
            builder = builder,
            privacyMode = privacyMode,
            kind = if (isOvertime) PresentationKind.TIMER_OVERTIME else PresentationKind.TIMER_RUNNING,
            timeEpochMs = dueAtMs,
            isTimer = true,
            chronoBaseMs = dueAtMs,
            chronoCountDown = !isOvertime,
            channelId = channelId,
            smallIconRes = iconRes,
            largeIconBitmap = null,
        )
        return builder.build()
    }

    private fun resolveTimerChannelId(
        isOvertime: Boolean,
        overtimeDeliveryPlan: DeliveryPlan?,
    ): String {
        val suppressChannelSound = isOvertime && (overtimeDeliveryPlan?.suppressChannelSound == true)
        val rawOvertimeChannel = overtimeDeliveryPlan?.channelId ?: NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2
        // When DND / Quiet Hours suppresses channel sound on an overtime timer, avoid switching onto
        // the audible timer_done_v2 channel (which would trigger Android's channel alarm tone on switch).
        return if (isOvertime) {
            if (suppressChannelSound && rawOvertimeChannel == NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2) {
                NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2
            } else {
                rawOvertimeChannel
            }
        } else {
            NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2
        }
    }

    private fun orderSecondaryThenPrimaryActions(
        actions: List<com.todoassistant.domain.presentation.PresentationAction>,
    ): List<com.todoassistant.domain.presentation.PresentationAction> {
        val secondary = actions.firstOrNull { !it.isPrimary }
        val primary = actions.firstOrNull { it.isPrimary }
        return listOfNotNull(secondary, primary).ifEmpty { actions.take(2) }
    }

    private fun buildTimerCardActions(
        occurrenceId: String,
        timezone: String,
        isOvertime: Boolean,
        actions: List<com.todoassistant.domain.presentation.PresentationAction>,
    ): List<NotifCardAction> {
        val ordered = orderSecondaryThenPrimaryActions(actions)
        return ordered.mapNotNull { act ->
            val pi = ReminderNotifier.buildPendingIntentForAction(
                context = context,
                occurrenceId = occurrenceId,
                timezone = timezone,
                kind = act.kind,
            ) ?: return@mapNotNull null
            val style = when {
                act.isPrimary && isOvertime -> NotifButtonStyle.PRIMARY_RED
                act.isPrimary -> NotifButtonStyle.PRIMARY_BLUE
                else -> NotifButtonStyle.SECONDARY
            }
            NotifCardAction(
                label = act.label.replace(" ", ""),
                pendingIntent = pi,
                style = style,
            )
        }
    }

    companion object {
        private const val GROUP_KEY_TIMER_ISLAND = "todo_timer_island"
        private const val GROUP_KEY_TIMER_CARD_PREFIX = "todo_timer_card_"
        private const val PROGRESS_MAX = 1000
        private const val GRADIENT_SEGMENTS = 8
        private const val MIN_RUNNING_PROGRESS_PERMILLE = 20
        private const val MIN_PROMOTED_PROGRESS_PERMILLE = 48
        private const val MIN_SPLIT_SEGMENT_PERMILLE = 40
        private const val GLASS_SAPPHIRE_COLOR = 0xFF2B42B8.toInt()
        private const val APPLE_RED_COLOR = 0xFFFF3B30.toInt()
        const val OVERTIME_CAPSULE_TEXT = "超时"

        private val RUNNING_ELAPSED_GRADIENT = intArrayOf(
            0xFF38BDF8.toInt(),
            0xFF1FA6F5.toInt(),
            0xFF0A8EF2.toInt(),
            0xFF007AFF.toInt(),
            0xFF1A69EE.toInt(),
            0xFF2E58E7.toInt(),
            0xFF434AE1.toInt(),
            0xFF5B3FDB.toInt(),
        )
        private val RUNNING_REMAINING_LIGHT_GRADIENT = intArrayOf(
            0xFFD9EFFD.toInt(),
            0xFFD7ECFE.toInt(),
            0xFFD6E9FE.toInt(),
            0xFFD6E5FE.toInt(),
            0xFFD9E3FD.toInt(),
            0xFFDDE1FC.toInt(),
            0xFFE1DFFB.toInt(),
            0xFFE5DDFB.toInt(),
        )
        private val RUNNING_REMAINING_DARK_GRADIENT = intArrayOf(
            0xFF21374B.toInt(),
            0xFF213550.toInt(),
            0xFF223454.toInt(),
            0xFF243257.toInt(),
            0xFF263159.toInt(),
            0xFF2A305B.toInt(),
            0xFF2E2F5C.toInt(),
            0xFF332E5E.toInt(),
        )
        private val OVERTIME_GRADIENT = intArrayOf(
            0xFFFF7A70.toInt(),
            0xFFFF665E.toInt(),
            0xFFFF524E.toInt(),
            0xFFFF3F3D.toInt(),
            0xFFF22F34.toInt(),
            0xFFE22230.toInt(),
            0xFFCE182C.toInt(),
            0xFFB81229.toInt(),
        )

        /**
         * Builds full-thickness 8-segment silky gradient segments (at most 9 total when splitting the
         * active segment under the cursor, strictly >= 40 permille per segment so AOSP/HyperOS
         * `NotificationProgressDrawable` never underflows into a single fallback bar) summing to 1000.
         */
        fun buildGlassGradientSegments(
            progressPermille: Int,
            isOvertime: Boolean,
            isDark: Boolean = false,
        ): List<Pair<Int, Int>> {
            val baseStep = PROGRESS_MAX / GRADIENT_SEGMENTS
            val remainder = PROGRESS_MAX - baseStep * GRADIENT_SEGMENTS
            if (isOvertime) {
                return List(GRADIENT_SEGMENTS) { idx ->
                    val len = baseStep + if (idx == GRADIENT_SEGMENTS - 1) remainder else 0
                    len to OVERTIME_GRADIENT[idx]
                }
            }
            val p = progressPermille.coerceIn(0, PROGRESS_MAX)
            val remainingPalette = if (isDark) RUNNING_REMAINING_DARK_GRADIENT else RUNNING_REMAINING_LIGHT_GRADIENT
            val out = ArrayList<Pair<Int, Int>>(GRADIENT_SEGMENTS + 1)
            var cursor = 0
            for (idx in 0 until GRADIENT_SEGMENTS) {
                val len = baseStep + if (idx == GRADIENT_SEGMENTS - 1) remainder else 0
                val start = cursor
                val end = cursor + len
                cursor = end
                val elapsedColor = RUNNING_ELAPSED_GRADIENT[idx]
                val remainColor = remainingPalette[idx]
                when {
                    p >= end -> out.add(len to elapsedColor)
                    p <= start -> out.add(len to remainColor)
                    else -> {
                        val elapsedLen = p - start
                        val remainLen = end - p
                        when {
                            elapsedLen < MIN_SPLIT_SEGMENT_PERMILLE -> out.add(len to remainColor)
                            remainLen < MIN_SPLIT_SEGMENT_PERMILLE -> out.add(len to elapsedColor)
                            else -> {
                                out.add(elapsedLen to elapsedColor)
                                out.add(remainLen to remainColor)
                            }
                        }
                    }
                }
            }
            return out
        }

        /**
         * SP-3 Scheme LA: Compact Super Island status bar capsule text (`"剩25分"` / `"<1分"`).
         */
        fun formatRunningCapsuleText(remainingMs: Long): String {
            if (remainingMs < 60_000L) return "<1分"
            val ceilMinutes = ((remainingMs + 59_999L) / 60_000L).coerceAtLeast(1L)
            return "剩${ceilMinutes}分"
        }

        internal fun buildPathASignature(
            notifId: Int,
            occurrenceId: String,
            title: String,
            dueAtMs: Long,
            isOvertime: Boolean,
            privacyMode: String,
            liveDisplayMode: String,
            totalActiveCount: Int,
            shouldAlert: Boolean,
        ): String = "$notifId|$occurrenceId|$title|$dueAtMs|$isOvertime|$privacyMode|$liveDisplayMode|$totalActiveCount|$shouldAlert"

        /**
         * Avoids re-invoking HyperOS Path A (`XmsfFirewallController`, 450ms MiPush blackout) on
         * routine minute ticks while native `HyperChronometer` is already counting down unchanged.
         */
        internal fun shouldSkipPathARepost(
            isProgressTick: Boolean,
            shouldAlert: Boolean,
            isOvertime: Boolean,
            previousSignature: String?,
            currentSignature: String,
            isCurrentlyPosted: Boolean,
        ): Boolean = isProgressTick &&
            !shouldAlert &&
            !isOvertime &&
            isCurrentlyPosted &&
            previousSignature != null &&
            previousSignature == currentSignature
    }
}
