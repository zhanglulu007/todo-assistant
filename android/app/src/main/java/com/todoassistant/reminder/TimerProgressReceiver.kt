package com.todoassistant.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.todoassistant.data.ApplicationScope
import com.todoassistant.reminder.notify.TimerNotifier
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class TimerProgressReceiver : BroadcastReceiver() {

    @Inject
    lateinit var timerNotifier: TimerNotifier

    @Inject
    lateinit var widgetUpdater: WidgetUpdater

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != AlarmConstants.ACTION_TIMER_PROGRESS_TICK) return
        val pendingResult = goAsync()
        appScope.launch {
            try {
                timerNotifier.sync()
                widgetUpdater.updateAllWidgets()
            } finally {
                pendingResult.finish()
            }
        }
    }
}
