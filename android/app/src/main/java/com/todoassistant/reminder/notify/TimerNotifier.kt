package com.todoassistant.reminder.notify

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.todoassistant.R
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Task
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.domain.presentation.PresentationModel
import com.todoassistant.domain.presentation.ReminderPresentation
import com.todoassistant.platform.LiveUpdateDiagnostics
import com.todoassistant.platform.hyperos.HyperIslandParamBuilder
import com.todoassistant.platform.hyperos.HyperIslandScene
import com.todoassistant.platform.hyperos.HyperIslandSupport
import com.todoassistant.reminder.AlarmConstants
import com.todoassistant.reminder.TimerLiveUpdateStatus
import com.todoassistant.reminder.TimerProgressScheduler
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
 * T-B3 / 01 §3.5–3.6: Unified Live Update timer notifier without any Foreground Service.
 *
 * - Each active timer gets its own notification ID (`NotificationIds.occurrenceNotificationId(occId)`)
 *   and is NOT grouped into `todo_reminders` (required for Live Update promotion).
 * - Transitions in-place from `timer_live_v2` (running countdown) to `timer_done_v2` (overtime count-up).
 * - Total duration comes from `action_logs.start_timer` so +10m never resets progress to 0% (N-07).
 * - Requests promotion on ALL API >= 36 via `Notification.EXTRA_REQUEST_PROMOTED_ONGOING` (N-08).
 * - Attaches HyperOS Super Island S1/S2 params when enabled & authorized (T-B4).
 * - Guarded by [Mutex] to prevent orphan notifications (N-04).
 */
@Singleton
class TimerNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val todoRepository: TodoRepository,
    private val preferencesRepository: DevicePreferencesRepository,
    private val progressScheduler: TimerProgressScheduler,
    private val liveUpdateDiagnostics: LiveUpdateDiagnostics,
) {
    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val syncMutex = Mutex()
    private val postedTimerIds = LinkedHashSet<Int>()

    fun canPostPromotedNotifications(): Boolean =
        liveUpdateDiagnostics.canPostPromotedNotifications()

    suspend fun sync(
        nowMs: Long = System.currentTimeMillis(),
        alertOccurrenceId: String? = null,
    ): TimerLiveUpdateStatus = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            NotificationChannelRegistry.ensureChannels(context)
            // Also clean up any legacy shared 900_100 notification ID from v1.0.0.
            notificationManager.cancel(AlarmConstants.TIMER_LIVE_NOTIFICATION_ID)

            val activeTimers = todoRepository.getActiveTimersSnapshot()
            val canPromoted = canPostPromotedNotifications()

            if (activeTimers.isEmpty()) {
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
            val startedAtMap = todoRepository.getTimerStartedAtMsMap(activeTimers.map { it.occurrence.id })
            val zone = ZoneId.systemDefault()

            val currentNotifIds = LinkedHashSet<Int>()
            var earliestNextStepMs: Long? = null
            var primaryVerified = false

            val useStaticWidgetCountdown = HyperIslandSupport.usesStaticWidgetTimerCountdown(context)

            activeTimers.forEachIndexed { idx, item ->
                val occ = item.occurrence
                val task = item.task
                val notifId = NotificationIds.occurrenceNotificationId(occ.id)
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
                val shouldAlert = isOvertime && (alertOccurrenceId == occ.id)

                val notification = buildTimerNotification(
                    item = item,
                    model = model,
                    isOvertime = isOvertime,
                    shouldAlert = shouldAlert,
                    privacyMode = privacyMode,
                    hyperIslandEnabled = hyperIslandEnabled,
                    zone = zone,
                )

                runCatching {
                    notificationManager.notify(notifId, notification)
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

                // Schedule next 10% progress update (and minute rollover tick on HyperOS static widgets).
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
                val minuteStep = if (useStaticWidgetCountdown) {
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

            // Cancel any previously posted timer notifications that are no longer active.
            val staleIds = postedTimerIds.filter { it !in currentNotifIds }
            for (staleId in staleIds) {
                notificationManager.cancel(staleId)
                postedTimerIds.remove(staleId)
            }
            // P2-1: Scan active notifications across BOTH timer_live_v2 and ongoing timer_done_v2
            // (overtime cards) in case process restarted, while leaving one-shot auto-done cards intact.
            runCatching {
                notificationManager.activeNotifications.forEach { sbn ->
                    val ch = sbn.notification.channelId
                    val isOngoing = (sbn.notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
                    val isStaleTimerCard = ch == NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2 ||
                        (ch == NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2 && isOngoing)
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
                usedForegroundService = false,
            )
        }
    }

    /**
     * Decision D3: When a NOTIFY timer auto-completes on due, replace its live card on the same ID
     * with a one-shot auto-cancel "已结束" notification.
     */
    suspend fun showTimerAutoCompleted(
        occurrence: Occurrence,
        task: Task,
        completedAtMs: Long,
        silentQuietDelivery: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        NotificationChannelRegistry.ensureChannels(context)
        val notifId = NotificationIds.occurrenceNotificationId(occurrence.id)
        val privacyMode = preferencesRepository.getLockscreenPrivacyMode()
        val channelId = if (silentQuietDelivery) {
            NotificationChannelRegistry.CHANNEL_QUIET_V2
        } else {
            NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2
        }
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_timer)
            .setColor(ReminderNotifier.accentColorInt(PresentationAccent.SUCCESS))
            .setContentTitle("${task.title} · 已结束")
            .setContentText("${task.timerMinutes ?: 0} 分钟计时已完成")
            .setWhen(completedAtMs)
            .setShowWhen(true)
            .setOngoing(false)
            .setAutoCancel(true)
            .setSilent(silentQuietDelivery)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(ReminderNotifier.buildDeepLinkOccurrenceIntent(context, occurrence.id))

        ReminderNotifier.applyPrivacy(context, builder, privacyMode, isTimer = false, chronoBaseMs = null)

        runCatching {
            notificationManager.notify(notifId, builder.build())
            postedTimerIds.remove(notifId)
            Log.i(AlarmConstants.LIVE_TIMER_LOG_TAG, "TIMER_AUTO_DONE_NOTIFIED occId=${occurrence.id} quiet=$silentQuietDelivery")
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
        isOvertime: Boolean,
        shouldAlert: Boolean,
        privacyMode: String,
        hyperIslandEnabled: Boolean,
        zone: ZoneId,
    ): Notification {
        val occ = item.occurrence
        val task = item.task
        val channelId = if (isOvertime) {
            NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2
        } else {
            NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2
        }
        val chrono = model.chronometer
        val dueAtMs = chrono?.baseEpochMs ?: occ.snoozeUntilMs ?: occ.scheduledAtMs ?: System.currentTimeMillis()
        val progressPermille = ((model.progress ?: if (isOvertime) 1f else 0f) * PROGRESS_MAX)
            .toInt()
            .coerceIn(0, PROGRESS_MAX)
        // P2-1: Since system Chronometer already renders live ticking seconds in the header,
        // keep notification body text non-contradictory ("至 HH:mm 结束" / "已到点 · 请确认完成").
        val liveBodyText = if (isOvertime) {
            "原定 ${TodoFormatting.formatEpochTime(dueAtMs, zone)} 结束 · 请确认完成"
        } else {
            "至 ${TodoFormatting.formatEpochTime(dueAtMs, zone)} 结束"
        }

        val extras = Bundle()
        // Request Live Update promotion on ALL API >= 36 (N-08 / 01 §5.1).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            extras.putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, true)
        }
        // Attach HyperOS Super Island S1/S2 params if enabled & authorized (T-B4).
        val scene = if (isOvertime) HyperIslandScene.TIMER_OVERTIME else HyperIslandScene.TIMER_RUNNING
        HyperIslandParamBuilder.attachIfSupported(
            context = context,
            extras = extras,
            model = model,
            scene = scene,
            userEnabled = hyperIslandEnabled,
            enableFloat = shouldAlert,
        )

        val contentPi = ReminderNotifier.buildDeepLinkOccurrenceIntent(context, occ.id)
        val accentInt = ReminderNotifier.accentColorInt(model.accent)
        val iconRes = if (isOvertime) R.drawable.ic_stat_alarm else R.drawable.ic_stat_timer

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            buildApi36Notification(
                channelId = channelId,
                iconRes = iconRes,
                accentColor = accentInt,
                item = item,
                model = model,
                bodyText = liveBodyText,
                dueAtMs = dueAtMs,
                isOvertime = isOvertime,
                shouldAlert = shouldAlert,
                progressPermille = progressPermille,
                privacyMode = privacyMode,
                contentPi = contentPi,
                extras = extras,
            )
        } else {
            buildCompatNotification(
                channelId = channelId,
                iconRes = iconRes,
                accentColor = accentInt,
                item = item,
                model = model,
                bodyText = liveBodyText,
                dueAtMs = dueAtMs,
                isOvertime = isOvertime,
                shouldAlert = shouldAlert,
                progressPermille = progressPermille,
                privacyMode = privacyMode,
                contentPi = contentPi,
                extras = extras,
            )
        }
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun buildApi36Notification(
        channelId: String,
        iconRes: Int,
        accentColor: Int,
        item: OccurrenceWithTask,
        model: PresentationModel,
        bodyText: String,
        dueAtMs: Long,
        isOvertime: Boolean,
        shouldAlert: Boolean,
        progressPermille: Int,
        privacyMode: String,
        contentPi: android.app.PendingIntent,
        extras: Bundle,
    ): Notification {
        val progressStyle = Notification.ProgressStyle()
            .addProgressSegment(
                Notification.ProgressStyle.Segment(PROGRESS_MAX).setColor(accentColor),
            )
            .setProgress(progressPermille)
            .setStyledByProgress(true)

        val builder = Notification.Builder(context, channelId)
            .setSmallIcon(iconRes)
            .setColor(accentColor)
            .setContentTitle(model.title)
            .setContentText(bodyText)
            .setStyle(progressStyle)
            .setOngoing(true)
            .setOnlyAlertOnce(!shouldAlert)
            .setUsesChronometer(true)
            .setChronometerCountDown(!isOvertime)
            .setWhen(dueAtMs)
            .setShowWhen(true)
            .setCategory(if (isOvertime) Notification.CATEGORY_ALARM else Notification.CATEGORY_PROGRESS)
            .setContentIntent(contentPi)
            .addExtras(extras)

        // 01 §3.6: Omit shortCriticalText while running so the status bar chip shows live Chronometer;
        // set "超时" in overtime state.
        if (isOvertime) {
            builder.setShortCriticalText("超时")
        }

        if (privacyMode == DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE) {
            builder.setVisibility(Notification.VISIBILITY_PRIVATE)
            val pub = Notification.Builder(context, channelId)
                .setSmallIcon(iconRes)
                .setContentTitle(if (isOvertime) "计时已到点" else "计时进行中")
                .setUsesChronometer(true)
                .setChronometerCountDown(!isOvertime)
                .setWhen(dueAtMs)
                .setShowWhen(true)
                .build()
            builder.setPublicVersion(pub)
        } else {
            builder.setVisibility(Notification.VISIBILITY_PUBLIC)
        }

        model.actions.take(3).forEach { act ->
            val pi = ReminderNotifier.buildPendingIntentForAction(
                context = context,
                occurrenceId = item.occurrence.id,
                timezone = item.task.timezone,
                kind = act.kind,
            )
            if (pi != null) {
                builder.addAction(Notification.Action.Builder(null as Icon?, act.label, pi).build())
            }
        }

        return builder.build()
    }

    private fun buildCompatNotification(
        channelId: String,
        iconRes: Int,
        accentColor: Int,
        item: OccurrenceWithTask,
        model: PresentationModel,
        bodyText: String,
        dueAtMs: Long,
        isOvertime: Boolean,
        shouldAlert: Boolean,
        progressPermille: Int,
        privacyMode: String,
        contentPi: android.app.PendingIntent,
        extras: Bundle,
    ): Notification {
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(iconRes)
            .setColor(accentColor)
            .setContentTitle(model.title)
            .setContentText(bodyText)
            .setProgress(PROGRESS_MAX, progressPermille, false)
            .setOngoing(true)
            .setOnlyAlertOnce(!shouldAlert)
            .setUsesChronometer(true)
            .setChronometerCountDown(!isOvertime)
            .setWhen(dueAtMs)
            .setShowWhen(true)
            .setCategory(if (isOvertime) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(contentPi)
            .addExtras(extras)

        ReminderNotifier.applyPrivacy(
            context = context,
            builder = builder,
            privacyMode = privacyMode,
            isTimer = true,
            chronoBaseMs = dueAtMs,
            chronoCountDown = !isOvertime,
        )
        ReminderNotifier.addActions(context, builder, item.occurrence, item.task, model.actions)
        return builder.build()
    }

    companion object {
        private const val PROGRESS_MAX = 1000
    }
}
