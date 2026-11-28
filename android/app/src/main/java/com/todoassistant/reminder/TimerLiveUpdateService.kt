package com.todoassistant.reminder

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.todoassistant.R
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Foreground service (`specialUse` / `countdown_timer`) driving live countdown progress updates
 * every 15 seconds while one or more `TriggerType.TIMER` occurrences are actively counting down.
 */
@AndroidEntryPoint
class TimerLiveUpdateService : Service() {

    @Inject
    lateinit var controller: TimerLiveUpdateController

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tickerJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ReminderNotificationHelper.ensureChannels(this)
        val initialNotification = cachedNotification ?: buildBootstrapNotification()
        val promotedToForeground = runCatching {
            startForeground(
                AlarmConstants.TIMER_LIVE_NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
            true
        }.onFailure { err ->
            Log.e(AlarmConstants.LIVE_TIMER_LOG_TAG, "FGS_START_FOREGROUND_ERROR err=${err.message}", err)
        }.getOrDefault(false)

        if (!promotedToForeground) {
            stopSelf()
            return START_NOT_STICKY
        }

        restartTickerLoop()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        tickerJob?.cancel()
        serviceScope.cancel()
        cachedNotification = null
        super.onDestroy()
    }

    private fun restartTickerLoop() {
        tickerJob?.cancel()
        tickerJob = serviceScope.launch {
            val manager = getSystemService(NotificationManager::class.java)
            while (isActive) {
                val nowMs = System.currentTimeMillis()
                val running = runCatching {
                    controller.getRunningCountdownTimers(nowMs)
                }.getOrDefault(emptyList())

                if (running.isEmpty()) {
                    cachedNotification = null
                    runCatching {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        manager.cancel(AlarmConstants.TIMER_LIVE_NOTIFICATION_ID)
                    }
                    Log.i(AlarmConstants.LIVE_TIMER_LOG_TAG, "LIVE_TIMER_SERVICE_SELF_STOP reason=no_active_timers")
                    stopSelf()
                    break
                }

                val primary = running.first()
                val extraCount = running.size - 1
                val notification = TimerLiveUpdateController.buildLiveTimerNotification(
                    context = applicationContext,
                    primary = primary,
                    extraCount = extraCount,
                    nowMs = nowMs,
                )
                cachedNotification = notification
                runCatching {
                    manager.notify(AlarmConstants.TIMER_LIVE_NOTIFICATION_ID, notification)
                }.onFailure { err ->
                    Log.w(AlarmConstants.LIVE_TIMER_LOG_TAG, "LIVE_TIMER_TICK_NOTIFY_ERROR err=${err.message}")
                }

                val dueAtMs = primary.occurrence.snoozeUntilMs ?: primary.occurrence.scheduledAtMs ?: nowMs
                val remainingMs = (dueAtMs - nowMs).coerceAtLeast(0L)
                val nextDelayMs = when {
                    remainingMs <= 0L -> 500L
                    remainingMs < REFRESH_INTERVAL_MS -> remainingMs + 250L
                    else -> REFRESH_INTERVAL_MS
                }
                delay(nextDelayMs)
            }
        }
    }

    private fun buildBootstrapNotification(): Notification =
        NotificationCompat.Builder(this, AlarmConstants.CHANNEL_TIMER_LIVE)
            .setSmallIcon(R.drawable.ic_notification_alarm)
            .setContentTitle("计时器进行中")
            .setContentText("正在更新倒计时进度…")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()

    companion object {
        const val ACTION_REFRESH = "com.todoassistant.action.TIMER_LIVE_REFRESH"
        private const val REFRESH_INTERVAL_MS = 15_000L

        @Volatile
        internal var cachedNotification: Notification? = null
    }
}
