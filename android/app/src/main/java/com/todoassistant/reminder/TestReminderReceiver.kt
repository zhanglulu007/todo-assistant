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
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.platform.dnd.SystemDndMonitor
import com.todoassistant.reminder.delivery.AlertLevel
import com.todoassistant.reminder.delivery.DeliveryPlanner
import com.todoassistant.reminder.delivery.DeliveryTriggerKind
import com.todoassistant.reminder.notify.NotificationChannelRegistry
import com.todoassistant.reminder.notify.NotificationIds
import com.todoassistant.reminder.notify.ReminderHapticsPlayer
import com.todoassistant.reminder.notify.ReminderNotifier
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * T-E1 / 02 §5.2: Fires the 10-second DND-aware rehearsal reminder from the Reliability Center
 * using live [SystemDndMonitor] + [DeliveryPlanner] so users observe real delivery branches.
 */
@AndroidEntryPoint
class TestReminderReceiver : BroadcastReceiver() {

    @Inject
    lateinit var systemDndMonitor: SystemDndMonitor

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    @Inject
    lateinit var reminderHapticsPlayer: ReminderHapticsPlayer

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != AlarmConstants.ACTION_TEST_REMINDER_FIRE) return
        val pendingResult = goAsync()
        appScope.launch {
            try {
                NotificationChannelRegistry.ensureChannels(context)
                val nowMs = System.currentTimeMillis()
                val dnd = systemDndMonitor.readSnapshot(nowMs)
                val settings = preferencesRepository.getDndStrategySettings()
                val plan = DeliveryPlanner.plan(
                    kind = DeliveryTriggerKind.CONFIRM_MAIN,
                    ackMode = AckMode.CONFIRM,
                    appQuietHoursSuppressed = false,
                    dnd = dnd,
                    settings = settings,
                    nowMs = nowMs,
                )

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
                val modeDesc = when {
                    !dnd.active -> "常规模式 · ${dnd.ringerLabelZh}"
                    else -> {
                        val shortStrategy = settings.strategy.labelZh.substringBefore("（")
                        "勿扰 · ${dnd.filterLabelZh}（$shortStrategy）"
                    }
                }
                val branchDesc = when (plan.alertLevel) {
                    AlertLevel.SOUND_AND_VIBRATE -> "有声弹出"
                    AlertLevel.VIBRATE_PULSE_ONLY -> "勿扰轻振"
                    AlertLevel.SILENT -> "静默入栏"
                }
                val cards = com.todoassistant.reminder.notify.NotificationCardRenderer.buildReminderCard(
                    context = context,
                    theme = com.todoassistant.reminder.notify.NotifCardTheme.BLUE,
                    iconRes = R.drawable.ic_stat_reminder,
                    headerText = "测试提醒",
                    badgeText = plan.subTextBadge ?: branchDesc,
                    title = "测试提醒已到达",
                    body = modeDesc,
                    actions = listOf(
                        com.todoassistant.reminder.notify.NotifCardAction(
                            label = "返回确认",
                            pendingIntent = pi,
                            style = com.todoassistant.reminder.notify.NotifButtonStyle.PRIMARY_BLUE,
                        ),
                    ),
                )
                val notif = NotificationCompat.Builder(context, plan.channelId)
                    .setSmallIcon(R.drawable.ic_stat_reminder)
                    .setColor(ReminderNotifier.accentColorInt(PresentationAccent.ACCENT))
                    .setContentTitle("测试提醒已到达 · $branchDesc")
                    .setContentText("$modeDesc，点击返回「提醒可靠性」确认")
                    .setSubText(plan.subTextBadge)
                    .setAutoCancel(true)
                    .setSilent(plan.suppressChannelSound)
                    .setOnlyAlertOnce(plan.onlyAlertOnce)
                    .setCategory(plan.category)
                    .setPriority(if (plan.suppressChannelSound) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_HIGH)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setContentIntent(pi)
                    .also {
                        com.todoassistant.reminder.notify.NotificationCardRenderer.applyCustomCard(
                            it,
                            cards,
                            enableHeadsUp = !plan.suppressChannelSound,
                        )
                    }
                    .build()

                runCatching {
                    manager.notify(NotificationIds.TEST_REMINDER, notif)
                    if (plan.alertLevel == AlertLevel.VIBRATE_PULSE_ONLY) {
                        reminderHapticsPlayer.playGentleConfirmPulse()
                    }
                    Log.i(
                        AlarmConstants.PROD_LOG_TAG,
                        "TEST_REMINDER_POSTED dnd=${dnd.active}/${dnd.filter} ch=${plan.channelId} level=${plan.alertLevel} reason=${plan.reason}",
                    )
                }.onFailure { err ->
                    Log.e(AlarmConstants.PROD_LOG_TAG, "TEST_REMINDER_POST_FAILED err=${err.message}", err)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
