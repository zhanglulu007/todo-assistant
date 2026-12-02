package com.todoassistant.reminder

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import com.todoassistant.MainActivity
import com.todoassistant.R
import com.todoassistant.reminder.notify.NotificationChannelRegistry
import com.todoassistant.reminder.notify.NotificationIds
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Legacy helper slimmed down in v1.1:
 * - Channel setup delegates directly to [NotificationChannelRegistry] (v2 channels, no `setBypassDnd`).
 * - Production notifications are now owned by `ReminderNotifier`, `TimerNotifier`, `DigestNotifier`,
 *   and `AlarmRingerService`.
 * - M0 Spike diagnostic notifications are retained here for Developer Options / `DebugScheduleReceiver`.
 */
object ReminderNotificationHelper {

    fun ensureChannels(context: Context): Boolean =
        NotificationChannelRegistry.ensureChannels(context)

    fun notificationIdFor(alarmId: Long): Int =
        10_000 + ((alarmId and 0x7FFF_FFFFL) % 100_000L).toInt()

    fun occurrenceNotificationId(occurrenceId: String): Int =
        NotificationIds.occurrenceNotificationId(occurrenceId)

    fun cancelOccurrenceNotification(context: Context, occurrenceId: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(NotificationIds.occurrenceNotificationId(occurrenceId))
    }

    fun showReminderNotification(
        context: Context,
        alarmId: Long,
        label: String,
        scheduledAt: Long,
        firedAt: Long,
        delayMs: Long,
        strongReminder: Boolean,
        wasColdStart: Boolean,
    ) {
        ensureChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java)

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            notificationIdFor(alarmId),
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val doneIntent = Intent(context, AlarmActionReceiver::class.java).apply {
            action = AlarmConstants.ACTION_ALARM_DONE
            data = Uri.parse("todoassistant://alarm-action/done/$alarmId")
            putExtra(AlarmConstants.EXTRA_ALARM_ID, alarmId)
        }
        val donePendingIntent = PendingIntent.getBroadcast(
            context,
            notificationIdFor(alarmId) + 1,
            doneIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val snoozeIntent = Intent(context, AlarmActionReceiver::class.java).apply {
            action = AlarmConstants.ACTION_ALARM_SNOOZE
            data = Uri.parse("todoassistant://alarm-action/snooze/$alarmId")
            putExtra(AlarmConstants.EXTRA_ALARM_ID, alarmId)
        }
        val snoozePendingIntent = PendingIntent.getBroadcast(
            context,
            notificationIdFor(alarmId) + 2,
            snoozeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        // R-11: Resolve system default timezone dynamically at format time (never static at class load).
        val timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())
        val scheduledText = timeFmt.format(Instant.ofEpochMilli(scheduledAt))
        val delaySign = if (delayMs >= 0) "+" else ""
        val modeLabel = if (wasColdStart) "冷启动" else "热进程"
        val bodyText = "计划 $scheduledText · 偏差 ${delaySign}${delayMs}ms · $modeLabel"

        val channelId = if (strongReminder) {
            NotificationChannelRegistry.CHANNEL_ALARM_V2
        } else {
            NotificationChannelRegistry.CHANNEL_REMINDER_V2
        }

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(if (strongReminder) R.drawable.ic_stat_alarm else R.drawable.ic_stat_reminder)
            .setContentTitle(if (strongReminder) "强提醒测试：$label" else "提醒测试：$label")
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setWhen(firedAt)
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(contentPendingIntent)
            .addAction(0, "完成", donePendingIntent)
            .addAction(0, "10分钟后", snoozePendingIntent)

        if (strongReminder) {
            val fullScreenIntent = Intent(context, FullScreenAlarmActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION
                putExtra(AlarmConstants.EXTRA_ALARM_ID, alarmId)
                putExtra(AlarmConstants.EXTRA_LABEL, label)
                putExtra(AlarmConstants.EXTRA_SCHEDULED_AT, scheduledAt)
                putExtra(AlarmConstants.EXTRA_FIRED_AT, firedAt)
                putExtra(AlarmConstants.EXTRA_DELAY_MS, delayMs)
                putExtra(AlarmConstants.EXTRA_WAS_COLD_START, wasColdStart)
            }
            val fullScreenPendingIntent = PendingIntent.getActivity(
                context,
                notificationIdFor(alarmId) + 3,
                fullScreenIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setFullScreenIntent(fullScreenPendingIntent, true)
        }

        val notifId = notificationIdFor(alarmId)
        runCatching {
            manager.notify(notifId, builder.build())
            Log.i(AlarmConstants.LOG_TAG, "SPIKE_NOTIFY id=$alarmId notifId=$notifId strong=$strongReminder")
        }.onFailure { err ->
            Log.e(AlarmConstants.LOG_TAG, "SPIKE_NOTIFY_FAILED id=$alarmId error=${err.message}", err)
        }
    }

    fun cancelNotification(context: Context, alarmId: Long) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(notificationIdFor(alarmId))
    }

    internal fun stableHashPositive(input: String): Int =
        NotificationIds.stableHashPositive(input)
}
