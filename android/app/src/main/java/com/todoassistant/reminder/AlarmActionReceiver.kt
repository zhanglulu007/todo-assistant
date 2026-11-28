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

@AndroidEntryPoint
class AlarmActionReceiver : BroadcastReceiver() {

    @Inject
    lateinit var scheduler: SpikeAlarmScheduler

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val alarmId = intent.getLongExtra(AlarmConstants.EXTRA_ALARM_ID, -1L)
        if (alarmId <= 0L) {
            Log.w(AlarmConstants.LOG_TAG, "ACTION_IGNORED action=$action invalid alarmId=$alarmId")
            return
        }

        val pendingResult = goAsync()
        appScope.launch {
            try {
                when (action) {
                    AlarmConstants.ACTION_ALARM_DONE -> scheduler.markDone(alarmId)
                    AlarmConstants.ACTION_ALARM_SNOOZE -> scheduler.snooze(alarmId)
                    else -> Log.w(AlarmConstants.LOG_TAG, "ACTION_UNKNOWN action=$action id=$alarmId")
                }
            } catch (t: Throwable) {
                Log.e(AlarmConstants.LOG_TAG, "ACTION_ERROR action=$action id=$alarmId error=${t.message}", t)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
