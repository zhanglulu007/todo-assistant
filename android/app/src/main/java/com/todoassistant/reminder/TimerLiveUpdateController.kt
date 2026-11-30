package com.todoassistant.reminder

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.todoassistant.MainActivity
import com.todoassistant.R
import com.todoassistant.data.TodoRepository
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.OccurrenceWithTask
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil

data class TimerLiveUpdateStatus(
    val active: Boolean,
    val primaryOccurrenceId: String? = null,
    val primaryTitle: String? = null,
    val activeCount: Int = 0,
    val canPostPromoted: Boolean = false,
    val usedForegroundService: Boolean = false,
)

/**
 * Coordinates the Android 16/17 Live Updates countdown notification (`TimerLiveUpdateService`)
 * whenever active timers start, finish, snooze, or change via local actions or remote M2 sync.
 */
@Singleton
class TimerLiveUpdateController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val todoRepository: TodoRepository,
) {
    private val notificationManager = context.getSystemService(NotificationManager::class.java)

    fun canPostPromotedNotifications(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            runCatching { notificationManager.canPostPromotedNotifications() }.getOrDefault(false)
        } else {
            false
        }

    suspend fun syncLiveTimerState(nowMs: Long = System.currentTimeMillis()): TimerLiveUpdateStatus =
        withContext(Dispatchers.IO) {
            ReminderNotificationHelper.ensureChannels(context)
            val running = getRunningCountdownTimers(nowMs)
            val canPromoted = canPostPromotedNotifications()

            if (running.isEmpty()) {
                TimerLiveUpdateService.cachedNotification = null
                notificationManager.cancel(AlarmConstants.TIMER_LIVE_NOTIFICATION_ID)
                runCatching {
                    context.stopService(Intent(context, TimerLiveUpdateService::class.java))
                }
                Log.i(
                    AlarmConstants.LIVE_TIMER_LOG_TAG,
                    "LIVE_TIMER_STOPPED activeCount=0 canPromoted=$canPromoted",
                )
                return@withContext TimerLiveUpdateStatus(
                    active = false,
                    activeCount = 0,
                    canPostPromoted = canPromoted,
                )
            }

            val primary = running.first()
            val extraCount = running.size - 1
            val notification = buildLiveTimerNotification(
                context = context,
                primary = primary,
                extraCount = extraCount,
                nowMs = nowMs,
            )
            TimerLiveUpdateService.cachedNotification = notification

            val fgsStarted = runCatching {
                val intent = Intent(context, TimerLiveUpdateService::class.java).apply {
                    action = TimerLiveUpdateService.ACTION_REFRESH
                }
                context.startForegroundService(intent)
                true
            }.onFailure { err ->
                Log.w(
                    AlarmConstants.LIVE_TIMER_LOG_TAG,
                    "LIVE_TIMER_FGS_FALLBACK err=${err.javaClass.simpleName}:${err.message}",
                )
            }.getOrDefault(false)

            if (!fgsStarted) {
                runCatching {
                    notificationManager.notify(AlarmConstants.TIMER_LIVE_NOTIFICATION_ID, notification)
                }.onFailure { err ->
                    Log.e(
                        AlarmConstants.LIVE_TIMER_LOG_TAG,
                        "LIVE_TIMER_FALLBACK_NOTIFY_ERROR err=${err.message}",
                        err,
                    )
                }
            }

            Log.i(
                AlarmConstants.LIVE_TIMER_LOG_TAG,
                "LIVE_TIMER_UPDATED occId=${primary.occurrence.id} title=\"${primary.task.title}\" " +
                    "activeCount=${running.size} fgs=$fgsStarted canPromoted=$canPromoted api=${Build.VERSION.SDK_INT}",
            )
            TimerLiveUpdateStatus(
                active = true,
                primaryOccurrenceId = primary.occurrence.id,
                primaryTitle = primary.task.title,
                activeCount = running.size,
                canPostPromoted = canPromoted,
                usedForegroundService = fgsStarted,
            )
        }

    suspend fun getRunningCountdownTimers(nowMs: Long = System.currentTimeMillis()): List<OccurrenceWithTask> =
        todoRepository.getActiveTimersSnapshot()
            .filter { item ->
                val occ = item.occurrence
                val dueAtMs = occ.snoozeUntilMs ?: occ.scheduledAtMs ?: 0L
                (occ.state == OccurrenceState.PENDING || occ.state == OccurrenceState.SNOOZED) && dueAtMs > nowMs
            }
            .sortedBy { it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE }

    companion object {
        private const val PROGRESS_MAX = 1000

        fun buildLiveTimerNotification(
            context: Context,
            primary: OccurrenceWithTask,
            extraCount: Int,
            nowMs: Long,
        ): Notification {
            val occ = primary.occurrence
            val task = primary.task
            val dueAtMs = occ.snoozeUntilMs ?: occ.scheduledAtMs ?: nowMs
            val totalDurationMs = if (occ.state == OccurrenceState.SNOOZED) {
                (dueAtMs - occ.updatedAtMs).coerceAtLeast(60_000L)
            } else {
                ((task.timerMinutes ?: 1) * 60_000L).coerceAtLeast(1_000L)
            }
            val remainingMs = (dueAtMs - nowMs).coerceAtLeast(0L)
            val elapsedFraction = (1.0 - remainingMs.toDouble() / totalDurationMs.toDouble()).coerceIn(0.0, 1.0)
            val progressPermille = (elapsedFraction * PROGRESS_MAX).toInt().coerceIn(0, PROGRESS_MAX)

            val shortCritical = formatShortCriticalText(remainingMs)
            val title = if (extraCount > 0) {
                "${task.title} (+$extraCount 个进行中)"
            } else {
                task.title
            }
            val targetTimeText = TodoRepository.formatTime(dueAtMs)
            val contentText = "预计 $targetTimeText 到点 · $shortCritical"

            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occ.id)
            }
            val contentPendingIntent = PendingIntent.getActivity(
                context,
                AlarmConstants.TIMER_LIVE_NOTIFICATION_ID,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val donePendingIntent = ReminderNotificationHelper.buildActionPendingIntent(
                context = context,
                occurrenceId = occ.id,
                action = AlarmConstants.ACTION_OCCURRENCE_DONE,
                timezone = task.timezone,
                codeBase = 2_300_000,
            )
            val snooze10mPendingIntent = ReminderNotificationHelper.buildActionPendingIntent(
                context = context,
                occurrenceId = occ.id,
                action = AlarmConstants.ACTION_TIMER_EXTEND_10M,
                timezone = task.timezone,
                codeBase = 2_600_000,
            )

            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                buildApi36PromotedNotification(
                    context = context,
                    title = title,
                    contentText = contentText,
                    shortCriticalText = shortCritical,
                    dueAtMs = dueAtMs,
                    progressPermille = progressPermille,
                    contentPendingIntent = contentPendingIntent,
                    donePendingIntent = donePendingIntent,
                    snooze10mPendingIntent = snooze10mPendingIntent,
                )
            } else {
                buildCompatNotification(
                    context = context,
                    title = title,
                    contentText = contentText,
                    dueAtMs = dueAtMs,
                    progressPermille = progressPermille,
                    contentPendingIntent = contentPendingIntent,
                    donePendingIntent = donePendingIntent,
                    snooze10mPendingIntent = snooze10mPendingIntent,
                )
            }
        }

        @RequiresApi(Build.VERSION_CODES.BAKLAVA)
        private fun buildApi36PromotedNotification(
            context: Context,
            title: String,
            contentText: String,
            shortCriticalText: String,
            dueAtMs: Long,
            progressPermille: Int,
            contentPendingIntent: PendingIntent,
            donePendingIntent: PendingIntent,
            snooze10mPendingIntent: PendingIntent,
        ): Notification {
            val progressStyle = Notification.ProgressStyle()
                .addProgressSegment(Notification.ProgressStyle.Segment(PROGRESS_MAX))
                .setProgress(progressPermille)
                .setStyledByProgress(true)

            val doneAction = Notification.Action.Builder(null as Icon?, "完成", donePendingIntent).build()
            val snoozeAction = Notification.Action.Builder(null as Icon?, "+10分钟", snooze10mPendingIntent).build()

            val builder = Notification.Builder(context, AlarmConstants.CHANNEL_TIMER_LIVE)
                .setSmallIcon(R.drawable.ic_notification_alarm)
                .setContentTitle(title)
                .setContentText(contentText)
                .setStyle(progressStyle)
                .setShortCriticalText(shortCriticalText)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .setWhen(dueAtMs)
                .setShowWhen(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(contentPendingIntent)
                .addAction(doneAction)
                .addAction(snoozeAction)
            if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
                builder.setRequestPromotedOngoing(true)
            }
            return builder.build()
        }

        private fun buildCompatNotification(
            context: Context,
            title: String,
            contentText: String,
            dueAtMs: Long,
            progressPermille: Int,
            contentPendingIntent: PendingIntent,
            donePendingIntent: PendingIntent,
            snooze10mPendingIntent: PendingIntent,
        ): Notification = NotificationCompat.Builder(context, AlarmConstants.CHANNEL_TIMER_LIVE)
            .setSmallIcon(R.drawable.ic_notification_alarm)
            .setContentTitle(title)
            .setContentText(contentText)
            .setProgress(PROGRESS_MAX, progressPermille, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setWhen(dueAtMs)
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(contentPendingIntent)
            .addAction(0, "完成", donePendingIntent)
            .addAction(0, "+10分钟", snooze10mPendingIntent)
            .build()

        internal fun formatShortCriticalText(remainingMs: Long): String {
            val clampedMs = remainingMs.coerceAtLeast(0L)
            return if (clampedMs < 60_000L) {
                val totalSeconds = ceil(clampedMs / 1_000.0).toLong().coerceIn(0L, 59L)
                String.format(Locale.US, "00:%02d", totalSeconds)
            } else {
                val remMin = ceil(clampedMs / 60_000.0).toLong().coerceAtLeast(1L)
                "剩 ${remMin}分"
            }
        }
    }
}
