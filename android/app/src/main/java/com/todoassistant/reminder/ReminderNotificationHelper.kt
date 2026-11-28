package com.todoassistant.reminder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import com.todoassistant.MainActivity
import com.todoassistant.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object ReminderNotificationHelper {

    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
        .withZone(ZoneId.systemDefault())

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val existing = manager.getNotificationChannel(AlarmConstants.CHANNEL_REMINDER)
        if (existing != null) return

        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val channel = NotificationChannel(
            AlarmConstants.CHANNEL_REMINDER,
            AlarmConstants.CHANNEL_REMINDER_NAME,
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "待办事项到期提醒与闹钟级通知"
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 350L, 200L, 350L)
            enableLights(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setBypassDnd(true)
            setSound(soundUri, audioAttributes)
        }
        manager.createNotificationChannel(channel)
    }

    fun notificationIdFor(alarmId: Long): Int =
        10_000 + ((alarmId and 0x7FFF_FFFFL) % 100_000L).toInt()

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

        val scheduledText = timeFormatter.format(Instant.ofEpochMilli(scheduledAt))
        val delaySign = if (delayMs >= 0) "+" else ""
        val modeLabel = if (wasColdStart) "冷启动" else "热进程"
        val bodyText = "计划 $scheduledText · 偏差 ${delaySign}${delayMs}ms · $modeLabel"

        val builder = NotificationCompat.Builder(context, AlarmConstants.CHANNEL_REMINDER)
            .setSmallIcon(R.drawable.ic_notification_alarm)
            .setContentTitle(if (strongReminder) "强提醒：$label" else "提醒：$label")
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setWhen(firedAt)
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(false)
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
            builder.setOngoing(true)
        }

        val notifId = notificationIdFor(alarmId)
        val canFullScreen = manager.canUseFullScreenIntent()
        val notificationsEnabled = manager.areNotificationsEnabled()
        runCatching {
            manager.notify(notifId, builder.build())
            Log.i(
                AlarmConstants.LOG_TAG,
                "NOTIFY id=$alarmId notifId=$notifId strong=$strongReminder enabled=$notificationsEnabled canFullScreen=$canFullScreen",
            )
        }.onFailure { err ->
            Log.e(AlarmConstants.LOG_TAG, "NOTIFY_FAILED id=$alarmId error=${err.message}", err)
        }
    }

    fun cancelNotification(context: Context, alarmId: Long) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(notificationIdFor(alarmId))
    }
}
