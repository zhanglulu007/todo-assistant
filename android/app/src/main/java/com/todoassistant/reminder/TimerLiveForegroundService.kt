package com.todoassistant.reminder

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.todoassistant.reminder.notify.NotificationIds

/**
 * Lightweight Foreground Service active ONLY while at least one countdown timer is running/overtime.
 * Keeps the custom RemoteViews timer card pinned on the main HyperOS 4.0 notification shade instead
 * of being folded into "更多通知" (unimportant notifications), and stops immediately when all timers end.
 */
class TimerLiveForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                isForegroundActive = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_OR_UPDATE -> {
                val notification = currentNotification
                if (notification == null) {
                    isForegroundActive = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        startForeground(
                            NotificationIds.TIMER_LIVE_FGS,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                        )
                    } else {
                        startForeground(NotificationIds.TIMER_LIVE_FGS, notification)
                    }
                    isForegroundActive = true
                }.onFailure { err ->
                    isForegroundActive = false
                    Log.w(AlarmConstants.LIVE_TIMER_LOG_TAG, "TIMER_FGS_START_FAILED err=${err.message}")
                    runCatching {
                        getSystemService(NotificationManager::class.java)
                            ?.notify(NotificationIds.TIMER_LIVE_FGS, notification)
                    }
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isForegroundActive = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val ACTION_START_OR_UPDATE = "com.todoassistant.action.TIMER_FGS_UPDATE"
        private const val ACTION_STOP = "com.todoassistant.action.TIMER_FGS_STOP"

        @Volatile
        private var currentNotification: Notification? = null

        @Volatile
        private var isForegroundActive: Boolean = false

        fun startOrUpdate(context: Context, notification: Notification): Boolean {
            currentNotification = notification
            if (isForegroundActive) {
                val updated = runCatching {
                    context.getSystemService(NotificationManager::class.java)
                        ?.notify(NotificationIds.TIMER_LIVE_FGS, notification)
                    true
                }.getOrDefault(false)
                if (updated) return true
            }
            val intent = Intent(context, TimerLiveForegroundService::class.java).apply {
                action = ACTION_START_OR_UPDATE
            }
            return runCatching {
                context.startForegroundService(intent)
                true
            }.onFailure { err ->
                Log.w(AlarmConstants.LIVE_TIMER_LOG_TAG, "TIMER_FGS_DISPATCH_FAILED err=${err.message}")
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            currentNotification = null
            isForegroundActive = false
            runCatching {
                context.stopService(Intent(context, TimerLiveForegroundService::class.java))
            }
            runCatching {
                context.getSystemService(NotificationManager::class.java)
                    ?.cancel(NotificationIds.TIMER_LIVE_FGS)
            }
        }
    }
}
