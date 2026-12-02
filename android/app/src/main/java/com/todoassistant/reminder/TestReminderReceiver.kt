package com.todoassistant.reminder

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import com.todoassistant.MainActivity
import com.todoassistant.R
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.reminder.notify.NotificationChannelRegistry
import com.todoassistant.reminder.notify.NotificationIds
import com.todoassistant.reminder.notify.ReminderNotifier

/**
 * T-E1 / 02 §3.2: Fires the 10-second test reminder from the Reliability Center so users can
 * verify notifications actually arrive on their device.
 */
class TestReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != AlarmConstants.ACTION_TEST_REMINDER_FIRE) return
        NotificationChannelRegistry.ensureChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java)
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
            NotificationIds.TEST_REMINDER,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(context, NotificationChannelRegistry.CHANNEL_REMINDER_V2)
            .setSmallIcon(R.drawable.ic_stat_reminder)
            .setColor(ReminderNotifier.accentColorInt(PresentationAccent.ACCENT))
            .setContentTitle("测试提醒已到达")
            .setContentText("你的提醒通道运行正常，点击返回「提醒可靠性」确认")
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(pi)
            .build()

        runCatching {
            manager.notify(NotificationIds.TEST_REMINDER, notif)
            Log.i(AlarmConstants.PROD_LOG_TAG, "TEST_REMINDER_POSTED")
        }.onFailure { err ->
            Log.e(AlarmConstants.PROD_LOG_TAG, "TEST_REMINDER_POST_FAILED err=${err.message}", err)
        }
    }
}
