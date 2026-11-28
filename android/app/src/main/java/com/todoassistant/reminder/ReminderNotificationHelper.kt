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
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object ReminderNotificationHelper {

    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
        .withZone(ZoneId.systemDefault())

    private val shortTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    private val dateTimeFormatter = DateTimeFormatter.ofPattern("M月d日 HH:mm")

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)

        if (manager.getNotificationChannel(AlarmConstants.CHANNEL_REMINDER) == null) {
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
                description = "待办事项到期提醒与需确认通知"
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 350L, 200L, 350L)
                enableLights(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setBypassDnd(true)
                setSound(soundUri, audioAttributes)
            }
            manager.createNotificationChannel(channel)
        }

        if (manager.getNotificationChannel(AlarmConstants.CHANNEL_ALARM) == null) {
            val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val alarmAudio = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val alarmChannel = NotificationChannel(
                AlarmConstants.CHANNEL_ALARM,
                AlarmConstants.CHANNEL_ALARM_NAME,
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "重要待办强提醒与全屏闹钟通知"
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 500L, 300L, 500L, 300L, 500L)
                enableLights(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setBypassDnd(true)
                setSound(alarmUri, alarmAudio)
            }
            manager.createNotificationChannel(alarmChannel)
        }

        if (manager.getNotificationChannel(AlarmConstants.CHANNEL_TIMER_LIVE) == null) {
            val timerLiveChannel = NotificationChannel(
                AlarmConstants.CHANNEL_TIMER_LIVE,
                AlarmConstants.CHANNEL_TIMER_LIVE_NAME,
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "进行中的计时器实时倒计时进度（静音常驻）"
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            manager.createNotificationChannel(timerLiveChannel)
        }
    }

    // -------------------------------------------------------------------------
    // M0 Spike Notifications (kept intact for Diagnostics)
    // -------------------------------------------------------------------------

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

    // -------------------------------------------------------------------------
    // M1 Production Occurrence Notifications
    // -------------------------------------------------------------------------

    fun occurrenceNotificationId(occurrenceId: String): Int =
        200_000 + (stableHashPositive(occurrenceId) % 500_000)

    fun showOccurrenceNotification(
        context: Context,
        occurrence: Occurrence,
        task: Task,
        firedAtMs: Long,
        isLeadReminder: Boolean,
        firedLeadMinutes: Int?,
    ) {
        ensureChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        val notifId = occurrenceNotificationId(occurrence.id)
        val isStrongAlarm = task.ackMode == AckMode.ALARM && !isLeadReminder
        val channelId = if (isStrongAlarm) AlarmConstants.CHANNEL_ALARM else AlarmConstants.CHANNEL_REMINDER

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occurrence.id)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            2_000_000 + (stableHashPositive("open:${occurrence.id}") % 300_000),
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val donePendingIntent = buildActionPendingIntent(
            context = context,
            occurrenceId = occurrence.id,
            action = AlarmConstants.ACTION_OCCURRENCE_DONE,
            timezone = task.timezone,
            codeBase = 2_300_000,
        )
        val snooze10mPendingIntent = buildActionPendingIntent(
            context = context,
            occurrenceId = occurrence.id,
            action = AlarmConstants.ACTION_OCCURRENCE_SNOOZE_10M,
            timezone = task.timezone,
            codeBase = 2_600_000,
        )
        val snooze1hPendingIntent = buildActionPendingIntent(
            context = context,
            occurrenceId = occurrence.id,
            action = AlarmConstants.ACTION_OCCURRENCE_SNOOZE_1H,
            timezone = task.timezone,
            codeBase = 2_900_000,
        )

        val title = when {
            isStrongAlarm -> "强提醒：${task.title}"
            task.triggerType == TriggerType.TIMER -> "计时结束：${task.title}"
            isLeadReminder -> "截止预警：${task.title}"
            else -> task.title
        }

        val subtitle = buildOccurrenceSubtitle(occurrence, task, isLeadReminder, firedLeadMinutes)
        val bigText = if (task.notes.isNotBlank()) "$subtitle\n${task.notes}" else subtitle

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification_alarm)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            .setWhen(firedAtMs)
            .setShowWhen(true)
            .setCategory(if (isStrongAlarm) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(task.ackMode == AckMode.NOTIFY || isLeadReminder)
            .setOngoing((task.ackMode == AckMode.CONFIRM || isStrongAlarm) && !isLeadReminder)
            .setContentIntent(contentPendingIntent)
            .addAction(0, "完成", donePendingIntent)
            .addAction(0, "10分钟后", snooze10mPendingIntent)
            .addAction(0, "1小时后", snooze1hPendingIntent)

        if (isStrongAlarm) {
            val fullScreenIntent = Intent(context, FullScreenAlarmActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION
                putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occurrence.id)
                putExtra(AlarmConstants.EXTRA_TITLE, task.title)
                putExtra(AlarmConstants.EXTRA_SUBTITLE, subtitle)
                putExtra(AlarmConstants.EXTRA_NOTES, task.notes)
                putExtra(AlarmConstants.EXTRA_SCHEDULED_AT, occurrence.scheduledAtMs ?: firedAtMs)
                putExtra(AlarmConstants.EXTRA_FIRED_AT, firedAtMs)
                putExtra(AlarmConstants.EXTRA_TIMEZONE, task.timezone)
            }
            val fullScreenPendingIntent = PendingIntent.getActivity(
                context,
                3_200_000 + (stableHashPositive("fs:${occurrence.id}") % 300_000),
                fullScreenIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setFullScreenIntent(fullScreenPendingIntent, true)
        }

        runCatching {
            manager.notify(notifId, builder.build())
            Log.i(
                AlarmConstants.PROD_LOG_TAG,
                "NOTIFY occId=${occurrence.id} notifId=$notifId mode=${task.ackMode.wireName} nag=${occurrence.nagCount} lead=$isLeadReminder",
            )
        }.onFailure { err ->
            Log.e(AlarmConstants.PROD_LOG_TAG, "NOTIFY_FAILED occId=${occurrence.id} err=${err.message}", err)
        }
    }

    fun cancelOccurrenceNotification(context: Context, occurrenceId: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(occurrenceNotificationId(occurrenceId))
    }

    // -------------------------------------------------------------------------
    // M3 Daily Missed Summary Notification
    // -------------------------------------------------------------------------

    fun showMissedSummaryNotification(
        context: Context,
        items: List<OccurrenceWithTask>,
        firedAtMs: Long,
    ) {
        if (items.isEmpty()) return
        ensureChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java)

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            AlarmConstants.MISSED_SUMMARY_NOTIFICATION_ID,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val zone = ZoneId.systemDefault()
        val topItems = items.take(4)
        val lines = topItems.map { item ->
            val timePart = item.occurrence.scheduledAtMs?.let {
                Instant.ofEpochMilli(it).atZone(zone).format(dateTimeFormatter)
            }
            if (timePart != null) "• ${item.task.title} ($timePart)" else "• ${item.task.title}"
        }
        val extraCount = (items.size - topItems.size).coerceAtLeast(0)
        val summaryLine = if (extraCount > 0) "另有 $extraCount 项待处理" else "点击查看并处理"

        val inboxStyle = NotificationCompat.InboxStyle()
            .setBigContentTitle("待办汇总 · 有 ${items.size} 项未确认/错过提醒")
            .setSummaryText(summaryLine)
        for (line in lines) {
            inboxStyle.addLine(line)
        }
        if (extraCount > 0) {
            inboxStyle.addLine("…以及另外 $extraCount 项")
        }

        val compactText = topItems.joinToString("、") { it.task.title }
        val builder = NotificationCompat.Builder(context, AlarmConstants.CHANNEL_REMINDER)
            .setSmallIcon(R.drawable.ic_notification_alarm)
            .setContentTitle("待办汇总 · 有 ${items.size} 项未确认/错过提醒")
            .setContentText(compactText)
            .setStyle(inboxStyle)
            .setWhen(firedAtMs)
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(contentPendingIntent)

        runCatching {
            manager.notify(AlarmConstants.MISSED_SUMMARY_NOTIFICATION_ID, builder.build())
            Log.i(
                AlarmConstants.SUMMARY_LOG_TAG,
                "MISSED_SUMMARY_POSTED count=${items.size} notifId=${AlarmConstants.MISSED_SUMMARY_NOTIFICATION_ID}",
            )
        }.onFailure { err ->
            Log.e(AlarmConstants.SUMMARY_LOG_TAG, "MISSED_SUMMARY_POST_FAILED err=${err.message}", err)
        }
    }

    internal fun buildActionPendingIntent(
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
            codeBase + (stableHashPositive("$action:$occurrenceId") % 250_000),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun buildOccurrenceSubtitle(
        occurrence: Occurrence,
        task: Task,
        isLeadReminder: Boolean,
        firedLeadMinutes: Int?,
    ): String {
        val zone = ZoneId.systemDefault()
        val scheduledText = occurrence.scheduledAtMs?.let {
            Instant.ofEpochMilli(it).atZone(zone).format(shortTimeFormatter)
        }
        val scheduledFullText = occurrence.scheduledAtMs?.let {
            Instant.ofEpochMilli(it).atZone(zone).format(dateTimeFormatter)
        }

        if (isLeadReminder && firedLeadMinutes != null) {
            val leadLabel = formatLeadMinutes(firedLeadMinutes)
            return if (scheduledFullText != null) {
                "提前 $leadLabel 提醒 · 截止 $scheduledFullText"
            } else {
                "提前 $leadLabel 提醒"
            }
        }

        val parts = ArrayList<String>()
        if (task.ackMode == AckMode.CONFIRM || task.ackMode == AckMode.ALARM) {
            val max = task.nagPolicy.safeMaxCount
            if (max > 0) {
                parts.add("第 ${occurrence.nagCount}/$max 次提醒")
            } else {
                parts.add("第 ${occurrence.nagCount} 次提醒")
            }
        } else {
            parts.add("到点提醒")
        }

        when (task.triggerType) {
            TriggerType.TIMER -> parts.add("${task.timerMinutes ?: 0} 分钟倒计时")
            TriggerType.DEADLINE -> if (scheduledFullText != null) parts.add("截止 $scheduledFullText")
            else -> if (scheduledText != null) parts.add("计划 $scheduledText")
        }

        return parts.joinToString(" · ")
    }

    fun formatLeadMinutes(minutes: Int): String = when {
        minutes >= 1440 && minutes % 1440 == 0 -> "${minutes / 1440} 天"
        minutes >= 60 && minutes % 60 == 0 -> "${minutes / 60} 小时"
        else -> "$minutes 分钟"
    }

    internal fun stableHashPositive(input: String): Int {
        var hash = 0x811C9DC5.toInt()
        for (ch in input) {
            hash = hash xor ch.code
            hash *= 0x01000193
        }
        return hash and 0x7FFF_FFFF
    }
}
