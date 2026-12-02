package com.todoassistant.reminder.notify

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import com.todoassistant.MainActivity
import com.todoassistant.R
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.Task
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.domain.presentation.PresentationAction
import com.todoassistant.domain.presentation.PresentationActionKind
import com.todoassistant.domain.presentation.PresentationIcon
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.domain.presentation.PresentationModel
import com.todoassistant.domain.presentation.ReminderPresentation
import com.todoassistant.reminder.AlarmConstants
import com.todoassistant.reminder.OccurrenceActionReceiver
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * T-B1 / 01 §3: Production notification builder for N1 (NOTIFY), N2 (CONFIRM), N4 (DEADLINE LEAD),
 * N9 (MISSED), N10 (QUIET), N11 (RELIABILITY STATUS), and N12 (GROUP SUMMARY).
 *
 * Strictly driven by [ReminderPresentation.of] with deep links, per-type monochrome small icons,
 * semantic accent tint (never `setColorized`), lockscreen privacy `publicVersion`, `deleteIntent`,
 * `timeoutAfter`, and reminder group summary.
 */
@Singleton
class ReminderNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencesRepository: DevicePreferencesRepository,
) {
    private val notificationManager = context.getSystemService(NotificationManager::class.java)

    suspend fun showReminder(
        occurrence: Occurrence,
        task: Task,
        firedAtMs: Long,
        isLeadReminder: Boolean = false,
        firedLeadMinutes: Int? = null,
        silentQuietDelivery: Boolean = false,
    ) {
        NotificationChannelRegistry.ensureChannels(context)
        val privacyMode = preferencesRepository.getLockscreenPrivacyMode()
        val zone = ZoneId.systemDefault()
        val model = ReminderPresentation.of(
            occurrence = occurrence,
            task = task,
            nowMs = firedAtMs,
            zone = zone,
            isLeadReminder = isLeadReminder,
            firedLeadMinutes = firedLeadMinutes,
        )

        val channelId = resolveChannelId(model.kind, task.ackMode, isLeadReminder, silentQuietDelivery)
        val notifId = NotificationIds.occurrenceNotificationId(occurrence.id)

        val builder = buildOccurrenceNotificationBuilder(
            context = context,
            channelId = channelId,
            occurrence = occurrence,
            task = task,
            model = model,
            firedAtMs = firedAtMs,
            privacyMode = privacyMode,
            silentQuietDelivery = silentQuietDelivery,
        )

        runCatching {
            notificationManager.notify(notifId, builder.build())
            Log.i(
                AlarmConstants.PROD_LOG_TAG,
                "NOTIFY_V2 occId=${occurrence.id} notifId=$notifId kind=${model.kind} channel=$channelId quiet=$silentQuietDelivery",
            )
        }.onFailure { err ->
            Log.e(AlarmConstants.PROD_LOG_TAG, "NOTIFY_V2_FAILED occId=${occurrence.id} err=${err.message}", err)
        }

        refreshGroupSummary(justPostedNotifId = notifId)
    }

    /**
     * N9: Replaces residual "第 6/6 次提醒" ongoing notification with a dismissible, silent "已错过" card.
     */
    suspend fun showMissedNotification(
        occurrence: Occurrence,
        task: Task,
        missedAtMs: Long,
    ) {
        NotificationChannelRegistry.ensureChannels(context)
        val privacyMode = preferencesRepository.getLockscreenPrivacyMode()
        val zone = ZoneId.systemDefault()
        val model = ReminderPresentation.of(
            occurrence = occurrence,
            task = task,
            nowMs = missedAtMs,
            zone = zone,
        )
        val notifId = NotificationIds.occurrenceNotificationId(occurrence.id)
        val nagCount = occurrence.nagCount.coerceAtLeast(1)
        val body = "${model.subtitle}（催办 ${nagCount} 次未确认）"

        val builder = NotificationCompat.Builder(context, NotificationChannelRegistry.CHANNEL_CONFIRM_V2)
            .setSmallIcon(R.drawable.ic_stat_confirm)
            .setColor(accentColorInt(PresentationAccent.DANGER))
            .setContentTitle("${task.title} · 已错过")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setWhen(missedAtMs)
            .setShowWhen(true)
            .setSilent(true)
            .setOngoing(false)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setGroup(NotificationIds.GROUP_REMINDERS)
            .setContentIntent(buildDeepLinkOccurrenceIntent(context, occurrence.id))
            .setDeleteIntent(buildDismissedPendingIntent(context, occurrence.id, task.timezone))

        applyPrivacy(context, builder, privacyMode, isTimer = false, chronoBaseMs = null)
        addActions(context, builder, occurrence, task, model.actions)

        runCatching {
            notificationManager.notify(notifId, builder.build())
            Log.i(AlarmConstants.PROD_LOG_TAG, "NOTIFY_MISSED occId=${occurrence.id} notifId=$notifId")
        }.onFailure { err ->
            Log.e(AlarmConstants.PROD_LOG_TAG, "NOTIFY_MISSED_FAILED occId=${occurrence.id} err=${err.message}", err)
        }
        refreshGroupSummary(justPostedNotifId = notifId)
    }

    /**
     * N11: Reliability status alert (at most once per 24 hours).
     */
    suspend fun maybePostReliabilityStatus(
        missingSummary: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!notificationManager.areNotificationsEnabled()) return false
        val lastAt = preferencesRepository.getLastStatusNotifAtMs()
        if (nowMs - lastAt < 24L * 3_600_000L) return false

        NotificationChannelRegistry.ensureChannels(context)
        val openIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("todoassistant://settings/reliability"),
            context,
            MainActivity::class.java,
        ).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            NotificationIds.RELIABILITY_STATUS,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notif = NotificationCompat.Builder(context, NotificationChannelRegistry.CHANNEL_STATUS_V2)
            .setSmallIcon(R.drawable.ic_stat_status)
            .setColor(accentColorInt(PresentationAccent.WARNING))
            .setContentTitle("提醒可能不准时：$missingSummary")
            .setContentText("点按前往「提醒可靠性」完成配置")
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()

        return runCatching {
            notificationManager.notify(NotificationIds.RELIABILITY_STATUS, notif)
            preferencesRepository.setLastStatusNotifAtMs(nowMs)
            true
        }.getOrDefault(false)
    }

    fun cancelReliabilityStatus() {
        notificationManager.cancel(NotificationIds.RELIABILITY_STATUS)
    }

    fun cancelOccurrenceNotification(occurrenceId: String) {
        val notifId = NotificationIds.occurrenceNotificationId(occurrenceId)
        notificationManager.cancel(notifId)
        refreshGroupSummary(justCancelledNotifId = notifId)
    }

    /**
     * N12 / P2-1: Posts or cancels the `todo_reminders` group summary with launcher badge count (`setNumber`).
     * Accounts for synchronous [justPostedNotifId] / [justCancelledNotifId] so NMS async enqueue
     * never causes stale summary counts. Timer Live Updates are intentionally NOT in `todo_reminders`.
     */
    fun refreshGroupSummary(
        attentionBadgeCount: Int? = null,
        justPostedNotifId: Int? = null,
        justCancelledNotifId: Int? = null,
    ) {
        runCatching {
            val activeIds = notificationManager.activeNotifications
                .filter { sbn ->
                    sbn.id != NotificationIds.GROUP_SUMMARY &&
                        sbn.notification.group == NotificationIds.GROUP_REMINDERS
                }
                .mapTo(LinkedHashSet()) { it.id }
            if (justPostedNotifId != null && justPostedNotifId != NotificationIds.GROUP_SUMMARY) {
                activeIds.add(justPostedNotifId)
            }
            if (justCancelledNotifId != null) {
                activeIds.remove(justCancelledNotifId)
            }
            if (activeIds.size < 2) {
                notificationManager.cancel(NotificationIds.GROUP_SUMMARY)
                return
            }

            val count = (attentionBadgeCount ?: activeIds.size).coerceAtLeast(activeIds.size)
            val openTodayIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("todoassistant://tab/today"),
                context,
                MainActivity::class.java,
            ).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val contentPi = PendingIntent.getActivity(
                context,
                NotificationIds.GROUP_SUMMARY,
                openTodayIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val summary = NotificationCompat.Builder(context, NotificationChannelRegistry.CHANNEL_REMINDER_V2)
                .setSmallIcon(R.drawable.ic_stat_digest)
                .setColor(accentColorInt(PresentationAccent.ACCENT))
                .setContentTitle("${activeIds.size} 条待办提醒")
                .setContentText("点击展开查看并处理")
                .setNumber(count)
                .setGroup(NotificationIds.GROUP_REMINDERS)
                .setGroupSummary(true)
                .setSilent(true)
                .setAutoCancel(true)
                .setContentIntent(contentPi)
                .build()

            notificationManager.notify(NotificationIds.GROUP_SUMMARY, summary)
        }.onFailure { err ->
            Log.w(AlarmConstants.PROD_LOG_TAG, "GROUP_SUMMARY_REFRESH_ERROR err=${err.message}")
        }
    }

    companion object {
        fun resolveChannelId(
            kind: PresentationKind,
            ackMode: AckMode,
            isLeadReminder: Boolean,
            silentQuietDelivery: Boolean,
        ): String = when {
            silentQuietDelivery -> NotificationChannelRegistry.CHANNEL_QUIET_V2
            kind == PresentationKind.LEAD_WARNING || isLeadReminder -> NotificationChannelRegistry.CHANNEL_DEADLINE_V2
            kind == PresentationKind.ALARM_RINGING -> NotificationChannelRegistry.CHANNEL_ALARM_V2
            kind == PresentationKind.NAGGING || ackMode == AckMode.CONFIRM -> NotificationChannelRegistry.CHANNEL_CONFIRM_V2
            else -> NotificationChannelRegistry.CHANNEL_REMINDER_V2
        }

        fun buildOccurrenceNotificationBuilder(
            context: Context,
            channelId: String,
            occurrence: Occurrence,
            task: Task,
            model: PresentationModel,
            firedAtMs: Long,
            privacyMode: String,
            silentQuietDelivery: Boolean = false,
        ): NotificationCompat.Builder {
            val isConfirmNag = model.kind == PresentationKind.NAGGING && !silentQuietDelivery
            val isLead = model.kind == PresentationKind.LEAD_WARNING
            val notesFirstLine = task.notes.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            val body = if (!notesFirstLine.isNullOrBlank()) {
                "${model.subtitle}\n$notesFirstLine"
            } else {
                model.subtitle
            }

            val builder = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(smallIconResFor(model.icon, model.kind))
                .setColor(accentColorInt(model.accent))
                .setContentTitle(model.title)
                .setContentText(model.subtitle)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setWhen(firedAtMs)
                .setShowWhen(true)
                .setCategory(
                    if (model.kind == PresentationKind.ALARM_RINGING) {
                        NotificationCompat.CATEGORY_ALARM
                    } else {
                        NotificationCompat.CATEGORY_REMINDER
                    },
                )
                .setPriority(
                    if (silentQuietDelivery) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH,
                )
                .setAutoCancel(!isConfirmNag)
                .setOngoing(isConfirmNag)
                .setSilent(silentQuietDelivery)
                .setGroup(NotificationIds.GROUP_REMINDERS)
                .setContentIntent(buildDeepLinkOccurrenceIntent(context, occurrence.id))
                .setDeleteIntent(buildDismissedPendingIntent(context, occurrence.id, task.timezone))

            if (isConfirmNag) {
                builder.setSubText(ReminderPresentation.formatNagCountSummary(occurrence, task))
                val timeoutMs = task.nagPolicy.safeIntervalMinutes.coerceAtLeast(1) * 60_000L
                builder.setTimeoutAfter(timeoutMs)
            } else if (isLead) {
                builder.setSubText("截止预警")
            } else if (silentQuietDelivery) {
                builder.setSubText("免打扰静默")
            }

            applyPrivacy(context, builder, privacyMode, isTimer = false, chronoBaseMs = null)
            addActions(context, builder, occurrence, task, model.actions)
            return builder
        }

        fun applyPrivacy(
            context: Context,
            builder: NotificationCompat.Builder,
            privacyMode: String,
            isTimer: Boolean,
            chronoBaseMs: Long?,
            chronoCountDown: Boolean = true,
        ) {
            if (privacyMode == DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE) {
                builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                val pubChannel = if (isTimer) {
                    NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2
                } else {
                    NotificationChannelRegistry.CHANNEL_REMINDER_V2
                }
                val pub = NotificationCompat.Builder(context, pubChannel)
                    .setSmallIcon(if (isTimer) R.drawable.ic_stat_timer else R.drawable.ic_stat_reminder)
                    .setContentTitle(if (isTimer) "计时进行中" else "待办助手")
                    .setContentText(if (isTimer) "解锁后查看计时详情" else "有待办提醒，解锁后查看详情")
                    .apply {
                        if (isTimer && chronoBaseMs != null) {
                            setUsesChronometer(true)
                            setChronometerCountDown(chronoCountDown)
                            setWhen(chronoBaseMs)
                            setShowWhen(true)
                        }
                    }
                    .build()
                builder.setPublicVersion(pub)
            } else {
                builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            }
        }

        fun addActions(
            context: Context,
            builder: NotificationCompat.Builder,
            occurrence: Occurrence,
            task: Task,
            actions: List<PresentationAction>,
        ) {
            actions.take(3).forEach { action ->
                val pi = buildPendingIntentForAction(context, occurrence.id, task.timezone, action.kind)
                if (pi != null) {
                    builder.addAction(0, action.label, pi)
                }
            }
        }

        fun buildPendingIntentForAction(
            context: Context,
            occurrenceId: String,
            timezone: String,
            kind: PresentationActionKind,
        ): PendingIntent? = when (kind) {
            PresentationActionKind.DONE -> buildActionBroadcast(
                context, occurrenceId, AlarmConstants.ACTION_OCCURRENCE_DONE, timezone, 2_300_000,
            )
            PresentationActionKind.SNOOZE_10M -> buildActionBroadcast(
                context, occurrenceId, AlarmConstants.ACTION_OCCURRENCE_SNOOZE_10M, timezone, 2_600_000,
            )
            PresentationActionKind.SNOOZE_1H -> buildActionBroadcast(
                context, occurrenceId, AlarmConstants.ACTION_OCCURRENCE_SNOOZE_1H, timezone, 2_900_000,
            )
            PresentationActionKind.SNOOZE_TONIGHT -> buildActionBroadcast(
                context, occurrenceId, AlarmConstants.ACTION_OCCURRENCE_SNOOZE_TONIGHT, timezone, 3_500_000,
            )
            PresentationActionKind.EXTEND_5M -> buildActionBroadcast(
                context, occurrenceId, AlarmConstants.ACTION_TIMER_EXTEND_5M, timezone, 3_800_000,
            )
            PresentationActionKind.EXTEND_10M -> buildActionBroadcast(
                context, occurrenceId, AlarmConstants.ACTION_TIMER_EXTEND_10M, timezone, 4_100_000,
            )
            PresentationActionKind.ACKNOWLEDGE -> buildActionBroadcast(
                context, occurrenceId, AlarmConstants.ACTION_OCCURRENCE_ACKNOWLEDGE, timezone, 4_400_000,
            )
            PresentationActionKind.OPEN, PresentationActionKind.RESCHEDULE, PresentationActionKind.REOPEN ->
                buildDeepLinkOccurrenceIntent(context, occurrenceId)
        }

        fun buildActionBroadcast(
            context: Context,
            occurrenceId: String,
            action: String,
            timezone: String,
            codeBase: Int,
        ): PendingIntent {
            val intent = Intent(context, OccurrenceActionReceiver::class.java).apply {
                this.action = action
                data = Uri.parse("todoassistant://occ-action/$action/${Uri.encode(occurrenceId)}")
                putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occurrenceId)
                putExtra(AlarmConstants.EXTRA_TIMEZONE, timezone)
            }
            return PendingIntent.getBroadcast(
                context,
                codeBase + (NotificationIds.stableHashPositive("$action:$occurrenceId") % 250_000),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        fun buildDismissedPendingIntent(
            context: Context,
            occurrenceId: String,
            timezone: String,
        ): PendingIntent = buildActionBroadcast(
            context = context,
            occurrenceId = occurrenceId,
            action = AlarmConstants.ACTION_OCCURRENCE_DISMISSED,
            timezone = timezone,
            codeBase = 4_700_000,
        )

        fun buildDeepLinkOccurrenceIntent(context: Context, occurrenceId: String): PendingIntent {
            val intent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("todoassistant://occurrence/${Uri.encode(occurrenceId)}"),
                context,
                MainActivity::class.java,
            ).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occurrenceId)
            }
            return PendingIntent.getActivity(
                context,
                2_000_000 + (NotificationIds.stableHashPositive("open:$occurrenceId") % 250_000),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        fun smallIconResFor(icon: PresentationIcon, kind: PresentationKind): Int = when (icon) {
            PresentationIcon.ALARM -> R.drawable.ic_stat_alarm
            PresentationIcon.TIMER -> R.drawable.ic_stat_timer
            PresentationIcon.CONFIRM -> R.drawable.ic_stat_confirm
            PresentationIcon.REMINDER, PresentationIcon.DEADLINE -> R.drawable.ic_stat_reminder
            else -> when (kind) {
                PresentationKind.ALARM_RINGING -> R.drawable.ic_stat_alarm
                PresentationKind.TIMER_RUNNING, PresentationKind.TIMER_OVERTIME -> R.drawable.ic_stat_timer
                PresentationKind.NAGGING, PresentationKind.MISSED -> R.drawable.ic_stat_confirm
                else -> R.drawable.ic_stat_reminder
            }
        }

        fun accentColorInt(accent: PresentationAccent): Int = when (accent) {
            PresentationAccent.DANGER -> 0xFFFF3B30.toInt()
            PresentationAccent.WARNING -> 0xFFFF9500.toInt()
            PresentationAccent.ACCENT -> 0xFF007AFF.toInt()
            PresentationAccent.AI -> 0xFF5856D6.toInt()
            PresentationAccent.SUCCESS -> 0xFF34C759.toInt()
            PresentationAccent.NEUTRAL -> 0xFF636366.toInt()
        }
    }
}
