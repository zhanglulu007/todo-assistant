package com.todoassistant.reminder.notify

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log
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
import com.todoassistant.platform.dnd.SystemDndMonitor
import com.todoassistant.platform.hyperos.HyperIslandSupport
import com.todoassistant.reminder.AlarmConstants
import com.todoassistant.reminder.TimerLiveUpdateStatus
import com.todoassistant.reminder.TimerProgressScheduler
import com.todoassistant.reminder.delivery.DeliveryPlan
import com.todoassistant.reminder.delivery.DeliveryPlanner
import com.todoassistant.reminder.delivery.DeliveryTriggerKind
import com.todoassistant.ui.components.TodoFormatting
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.ZoneId
import javax.inject.Inject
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
    private val progressScheduler: TimerProgressScheduler,
    private val liveUpdateDiagnostics: LiveUpdateDiagnostics,
    private val reminderNotifier: ReminderNotifier,
) {
    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val syncMutex = Mutex()
    private val postedTimerIds = LinkedHashSet<Int>()

    fun canPostPromotedNotifications(): Boolean =
        liveUpdateDiagnostics.canPostPromotedNotifications()

    suspend fun sync(
        nowMs: Long = System.currentTimeMillis(),
        alertOccurrenceId: String? = null,
        suppressAlertSound: Boolean = false,
        overtimeDeliveryPlan: com.todoassistant.reminder.delivery.DeliveryPlan? = null,
    ): TimerLiveUpdateStatus = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            NotificationChannelRegistry.ensureChannels(context)
            notificationManager.cancel(AlarmConstants.TIMER_LIVE_NOTIFICATION_ID)

            val activeTimers = todoRepository.getActiveTimersSnapshot()
            val canPromoted = canPostPromotedNotifications()

            if (activeTimers.isEmpty()) {
                com.todoassistant.reminder.TimerLiveForegroundService.stop(context)
                cancelAllPostedTimers()
                progressScheduler.cancel()
                Log.i(AlarmConstants.LIVE_TIMER_LOG_TAG, "TIMER_SYNC_EMPTY canPromoted=$canPromoted")
                return@withLock TimerLiveUpdateStatus(
                    active = false,
                    activeCount = 0,
                    canPostPromoted = canPromoted,
                    usedForegroundService = false,
                )
            }

            val privacyMode = preferencesRepository.getLockscreenPrivacyMode()
            val hyperIslandEnabled = preferencesRepository.isHyperIslandEnabled()
            val quietPolicy = preferencesRepository.getQuietHoursPolicy()
            val dndSnapshot = systemDndMonitor.readSnapshot(nowMs)
            val dndSettings = preferencesRepository.getDndStrategySettings()
            val startedAtMap = todoRepository.getTimerStartedAtMsMap(activeTimers.map { it.occurrence.id })
            val zone = ZoneId.systemDefault()
            val localTz = zone.id

            val currentNotifIds = LinkedHashSet<Int>()
            var earliestNextStepMs: Long? = null
            var primaryVerified = false
            var primaryUsedFgs = false

            val needsMinuteCapsuleTick = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA ||
                HyperIslandSupport.usesStaticWidgetTimerCountdown(context)

            activeTimers.forEachIndexed { idx, item ->
                val occ = item.occurrence
                val task = item.task
                val notifId = if (idx == 0) NotificationIds.TIMER_LIVE_FGS else NotificationIds.occurrenceNotificationId(occ.id)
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

                val notification = buildTimerNotification(
                    item = item,
                    model = model,
                    nowMs = nowMs,
                    isOvertime = isOvertime,
                    shouldAlert = shouldAlert,
                    privacyMode = privacyMode,
                    hyperIslandEnabled = hyperIslandEnabled,
                    zone = zone,
                    overtimeDeliveryPlan = effectiveOvertimePlan,
                )

                runCatching {
                    if (idx == 0) {
                        val fgsOk = com.todoassistant.reminder.TimerLiveForegroundService.startOrUpdate(context, notification)
                        primaryUsedFgs = fgsOk
                        if (!fgsOk) {
                            notificationManager.notify(notifId, notification)
                        }
                        // Clean up any legacy per-occurrence notification ID for the primary timer
                        val legacyId = NotificationIds.occurrenceNotificationId(occ.id)
                        if (legacyId != notifId) {
                            notificationManager.cancel(legacyId)
                            postedTimerIds.remove(legacyId)
                        }
                    } else {
                        notificationManager.notify(notifId, notification)
                    }
                    postedTimerIds.add(notifId)
                }.onFailure { err ->
                    Log.e(
                        AlarmConstants.LIVE_TIMER_LOG_TAG,
                        "TIMER_NOTIFY_FAILED occId=${occ.id} err=${err.message}",
                        err,
                    )
                }

                if (idx == 0 && !primaryVerified) {
                    primaryVerified = true
                    liveUpdateDiagnostics.verifyPostedNotification(notifId, notification)
                }

                val due = occ.snoozeUntilMs ?: occ.scheduledAtMs ?: nowMs
                val tenPctStep = if (!isOvertime) {
                    val effectiveStart = startedAtMs ?: (due - ((task.timerMinutes ?: 1) * 60_000L))
                    TimerProgressScheduler.computeNextTenPercentBoundaryMs(
                        startedAtMs = effectiveStart,
                        dueAtMs = due,
                        nowMs = nowMs,
                    )
                } else {
                    null
                }
                val minuteStep = if (needsMinuteCapsuleTick) {
                    TimerProgressScheduler.computeNextMinuteTransitionMs(
                        dueAtMs = due,
                        nowMs = nowMs,
                        isOvertime = isOvertime,
                    )
                } else {
                    null
                }
                val nextStep = listOfNotNull(tenPctStep, minuteStep).minOrNull()
                val currentEarliest = earliestNextStepMs
                if (nextStep != null && (currentEarliest == null || nextStep < currentEarliest)) {
                    earliestNextStepMs = nextStep
                }
            }

            val staleIds = postedTimerIds.filter { it !in currentNotifIds }
            for (staleId in staleIds) {
                notificationManager.cancel(staleId)
                postedTimerIds.remove(staleId)
            }
            runCatching {
                notificationManager.activeNotifications.forEach { sbn ->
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

            progressScheduler.scheduleNextStep(earliestNextStepMs)

            val primary = activeTimers.first()
            Log.i(
                AlarmConstants.LIVE_TIMER_LOG_TAG,
                "TIMER_SYNC_OK count=${activeTimers.size} primary=${primary.occurrence.id} canPromoted=$canPromoted nextStep=$earliestNextStepMs",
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

    private fun cancelAllPostedTimers() {
        for (id in postedTimerIds.toList()) {
            notificationManager.cancel(id)
        }
        postedTimerIds.clear()
        runCatching {
            notificationManager.activeNotifications.forEach { sbn ->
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

    private fun buildTimerNotification(
        item: OccurrenceWithTask,
        model: PresentationModel,
        nowMs: Long,
        isOvertime: Boolean,
        shouldAlert: Boolean,
        privacyMode: String,
        hyperIslandEnabled: Boolean,
        zone: ZoneId,
        overtimeDeliveryPlan: com.todoassistant.reminder.delivery.DeliveryPlan? = null,
    ): Notification {
        val occ = item.occurrence
        val task = item.task
        val suppressChannelSound = isOvertime && (overtimeDeliveryPlan?.suppressChannelSound == true)
        val rawOvertimeChannel = overtimeDeliveryPlan?.channelId ?: NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2
        // When DND / Quiet Hours suppresses channel sound on an overtime timer, avoid switching onto
        // the audible timer_done_v2 channel (which would trigger Android's channel alarm tone on switch).
        val channelId = if (isOvertime) {
            if (suppressChannelSound && rawOvertimeChannel == NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2) {
                NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2
            } else {
                rawOvertimeChannel
            }
        } else {
            NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2
        }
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
            "已超时·原定 $endClock"
        } else {
            "倒计时·至 $endClock 结束"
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
        val accentInt = ReminderNotifier.accentColorInt(model.indicatorAccent)
        val iconRes = if (isOvertime) R.drawable.ic_stat_alarm else R.drawable.ic_stat_timer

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

    private fun buildTimerCardActions(
        occurrenceId: String,
        timezone: String,
        isOvertime: Boolean,
        actions: List<com.todoassistant.domain.presentation.PresentationAction>,
    ): List<NotifCardAction> {
        val secondary = actions.firstOrNull { !it.isPrimary }
        val primary = actions.firstOrNull { it.isPrimary }
        val ordered = listOfNotNull(secondary, primary).ifEmpty { actions.take(2) }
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
        private const val PROGRESS_MAX = 1000
        private const val MIN_RUNNING_PROGRESS_PERMILLE = 20

        /**
         * SP-3 Scheme LA: Compact Super Island status bar capsule text (`"剩25分"` / `"<1分"`).
         */
        fun formatRunningCapsuleText(remainingMs: Long): String {
            if (remainingMs < 60_000L) return "<1分"
            val ceilMinutes = ((remainingMs + 59_999L) / 60_000L).coerceAtLeast(1L)
            return "剩${ceilMinutes}分"
        }
    }
}
