package com.todoassistant.reminder

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.TileService
import com.todoassistant.data.ApplicationScope
import com.todoassistant.platform.ScreenStateTracker
import com.todoassistant.reminder.notify.TimerNotifier
import com.todoassistant.tile.QuickTimerTileService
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
    lateinit var screenStateTracker: ScreenStateTracker

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != AlarmConstants.ACTION_TIMER_PROGRESS_TICK) return
        val pendingResult = goAsync()
        appScope.launch {
            try {
                val interactive = screenStateTracker.isInteractive
                android.util.Log.d(
                    AlarmConstants.LIVE_TIMER_LOG_TAG,
                    "TIMER_PROGRESS_TICK_FIRED interactive=$interactive",
                )
                timerNotifier.sync(isProgressTick = true)
                if (interactive) {
                    widgetUpdater.updateActiveTimerWidgets()
                    val appCtx = context.applicationContext
                    runCatching {
                        TileService.requestListeningState(
                            appCtx,
                            ComponentName(appCtx, QuickTimerTileService::class.java),
                        )
                    }
                } else {
                    screenStateTracker.markTimerWidgetsDirtyWhileScreenOff()
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
