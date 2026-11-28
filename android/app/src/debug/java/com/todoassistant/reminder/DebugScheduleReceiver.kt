package com.todoassistant.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.todoassistant.data.ApplicationScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Debug-only exported BroadcastReceiver for ADB-driven Spike 1 verification.
 *
 * Example:
 * `adb shell am broadcast -a com.todoassistant.DEBUG_SCHEDULE -n com.todoassistant/.reminder.DebugScheduleReceiver --ei seconds 15 --ez strong false`
 */
@AndroidEntryPoint
class DebugScheduleReceiver : BroadcastReceiver() {

    @Inject
    lateinit var scheduler: SpikeAlarmScheduler

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_DEBUG_SCHEDULE) return

        val hasSeconds = intent.hasExtra(EXTRA_SECONDS)
        val hasMinutes = intent.hasExtra(EXTRA_MINUTES)
        val seconds = intent.getIntExtra(EXTRA_SECONDS, 0).coerceAtLeast(0)
        val minutes = when {
            hasMinutes -> intent.getIntExtra(EXTRA_MINUTES, 0).coerceAtLeast(0)
            hasSeconds -> 0
            else -> 1
        }
        val strong = intent.getBooleanExtra(EXTRA_STRONG, false)
        val totalSeconds = (minutes * 60L + seconds).let { if (it <= 0L) 60L else it }
        val delayMs = totalSeconds * 1_000L

        val label = buildString {
            append(if (strong) "ADB 强提醒 (" else "ADB 测试 (")
            if (minutes > 0) append("+${minutes}分")
            if (seconds > 0) append("+${seconds}秒")
            if (minutes == 0 && seconds == 0) append("+1分")
            append(")")
        }

        val pendingResult = goAsync()
        appScope.launch {
            try {
                ReminderNotificationHelper.ensureChannels(context.applicationContext)
                val saved = scheduler.scheduleTestAlarm(
                    delayMillis = delayMs,
                    label = label,
                    strongReminder = strong,
                )
                Log.i(
                    AlarmConstants.LOG_TAG,
                    "DEBUG_SCHEDULE_OK id=${saved.id} totalSeconds=$totalSeconds strong=$strong scheduledAt=${saved.scheduledAt}",
                )
            } catch (t: Throwable) {
                Log.e(AlarmConstants.LOG_TAG, "DEBUG_SCHEDULE_ERROR error=${t.message}", t)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_DEBUG_SCHEDULE = "com.todoassistant.DEBUG_SCHEDULE"
        const val EXTRA_SECONDS = "seconds"
        const val EXTRA_MINUTES = "minutes"
        const val EXTRA_STRONG = "strong"
    }
}
