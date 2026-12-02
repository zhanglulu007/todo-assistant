package com.todoassistant.reminder.notify

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import com.todoassistant.MainActivity
import com.todoassistant.R
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.domain.presentation.ReminderPresentation
import com.todoassistant.reminder.AlarmConstants
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * T-B1 / 01 §3.7–3.8: Daily Summary Digest (N7) and Boot/Freeze Catch-up Batch Digest (N8).
 */
@Singleton
class DigestNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencesRepository: DevicePreferencesRepository,
) {
    private val notificationManager = context.getSystemService(NotificationManager::class.java)

    fun areNotificationsEnabled(): Boolean = notificationManager.areNotificationsEnabled()

    suspend fun showDailyDigest(
        items: List<OccurrenceWithTask>,
        firedAtMs: Long,
    ): Boolean {
        if (items.isEmpty() || !notificationManager.areNotificationsEnabled()) return false
        NotificationChannelRegistry.ensureChannels(context)
        val privacyMode = preferencesRepository.getLockscreenPrivacyMode()
        val zone = ZoneId.systemDefault()
        val startOfTodayMs = Instant.ofEpochMilli(firedAtMs).atZone(zone)
            .toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()

        val hasYesterdayItems = items.any {
            val s = it.occurrence.scheduledAtMs
            s != null && s < startOfTodayMs
        }
        val title = if (hasYesterdayItems) {
            "昨天有 ${items.size} 项未处理"
        } else {
            "今天有 ${items.size} 项待确认"
        }

        val topItems = items.take(5)
        val extraCount = (items.size - topItems.size).coerceAtLeast(0)
        val inbox = NotificationCompat.InboxStyle()
            .setBigContentTitle(title)
            .setSummaryText(if (extraCount > 0) "…另有 $extraCount 项" else "点击前往「需要处理」")
        for (item in topItems) {
            val t = item.occurrence.scheduledAtMs?.let {
                ReminderPresentation.formatRelativeDateTime(it, firedAtMs, zone)
            }
            val line = if (t != null) "• ${item.task.title}（$t）" else "• ${item.task.title}"
            inbox.addLine(line)
        }
        if (extraCount > 0) {
            inbox.addLine("…另有 $extraCount 项")
        }

        val openTodayPi = buildOpenTodayPendingIntent(NotificationIds.DAILY_DIGEST)
        val compact = topItems.joinToString("、") { it.task.title }

        val builder = NotificationCompat.Builder(context, NotificationChannelRegistry.CHANNEL_DIGEST_V2)
            .setSmallIcon(R.drawable.ic_stat_digest)
            .setColor(ReminderNotifier.accentColorInt(PresentationAccent.ACCENT))
            .setContentTitle(title)
            .setContentText(compact)
            .setStyle(inbox)
            .setWhen(firedAtMs)
            .setShowWhen(true)
            .setNumber(items.size)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openTodayPi)
            .addAction(0, "去处理", openTodayPi)

        ReminderNotifier.applyPrivacy(context, builder, privacyMode, isTimer = false, chronoBaseMs = null)

        return runCatching {
            notificationManager.notify(NotificationIds.DAILY_DIGEST, builder.build())
            Log.i(AlarmConstants.SUMMARY_LOG_TAG, "DAILY_DIGEST_POSTED count=${items.size}")
            true
        }.onFailure { err ->
            Log.e(AlarmConstants.SUMMARY_LOG_TAG, "DAILY_DIGEST_POST_FAILED err=${err.message}", err)
        }.getOrDefault(false)
    }

    fun cancelDailyDigest() {
        notificationManager.cancel(NotificationIds.DAILY_DIGEST)
    }

    /**
     * N8: Catch-up summary posted when >= 3 overdue alarms accumulated during device reboot or freeze.
     */
    suspend fun showCatchupSummary(
        items: List<OccurrenceWithTask>,
        nowMs: Long,
    ): Boolean {
        if (items.isEmpty() || !notificationManager.areNotificationsEnabled()) return false
        NotificationChannelRegistry.ensureChannels(context)
        val privacyMode = preferencesRepository.getLockscreenPrivacyMode()
        val zone = ZoneId.systemDefault()
        val title = "错过了 ${items.size} 个提醒"
        val top = items.take(5)
        val extra = (items.size - top.size).coerceAtLeast(0)
        val inbox = NotificationCompat.InboxStyle()
            .setBigContentTitle(title)
            .setSummaryText(if (extra > 0) "…另有 $extra 项" else "点击查看并处理")
        for (item in top) {
            val t = item.occurrence.scheduledAtMs?.let {
                ReminderPresentation.formatRelativeDateTime(it, nowMs, zone)
            }
            inbox.addLine(if (t != null) "• ${item.task.title}（$t）" else "• ${item.task.title}")
        }
        if (extra > 0) inbox.addLine("…另有 $extra 项")

        val openTodayPi = buildOpenTodayPendingIntent(NotificationIds.CATCHUP_DIGEST)
        val builder = NotificationCompat.Builder(context, NotificationChannelRegistry.CHANNEL_DIGEST_V2)
            .setSmallIcon(R.drawable.ic_stat_digest)
            .setColor(ReminderNotifier.accentColorInt(PresentationAccent.WARNING))
            .setContentTitle(title)
            .setContentText(top.joinToString("、") { it.task.title })
            .setStyle(inbox)
            .setWhen(nowMs)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(openTodayPi)
            .addAction(0, "去处理", openTodayPi)

        ReminderNotifier.applyPrivacy(context, builder, privacyMode, isTimer = false, chronoBaseMs = null)

        return runCatching {
            notificationManager.notify(NotificationIds.CATCHUP_DIGEST, builder.build())
            Log.i(AlarmConstants.PROD_LOG_TAG, "CATCHUP_DIGEST_POSTED count=${items.size}")
            true
        }.getOrDefault(false)
    }

    private fun buildOpenTodayPendingIntent(requestCode: Int): PendingIntent {
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("todoassistant://tab/today"),
            context,
            MainActivity::class.java,
        ).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
