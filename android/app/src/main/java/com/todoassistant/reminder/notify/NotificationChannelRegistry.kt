package com.todoassistant.reminder.notify

import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import com.todoassistant.reminder.AlarmConstants

data class ChannelHealthInfo(
    val channelId: String,
    val displayName: String,
    val importance: Int,
    val expectedMinImportance: Int,
    val hasSound: Boolean,
    val expectsSound: Boolean,
    val canBypassDnd: Boolean,
) {
    val isDisabled: Boolean
        get() = importance == NotificationManager.IMPORTANCE_NONE

    val isDegraded: Boolean
        get() = isDisabled || importance < expectedMinImportance || (expectsSound && !hasSound)
}

/**
 * v1.1 Notification Channel Registry (`01-系统集成界面设计.md` §2).
 * Creates 3 groups and 9 v2 channels, deletes deprecated v1 channels without calling `setBypassDnd(true)`,
 * and exposes channel health inspection for the Reliability Center.
 */
object NotificationChannelRegistry {

    const val GROUP_REMINDERS = "group_reminders"
    const val GROUP_TIMERS = "group_timers"
    const val GROUP_OTHER = "group_other"

    const val CHANNEL_REMINDER_V2 = "reminder_v2"
    const val CHANNEL_CONFIRM_V2 = "confirm_v2"
    const val CHANNEL_ALARM_V2 = "alarm_v2"
    const val CHANNEL_DEADLINE_V2 = "deadline_v2"
    const val CHANNEL_TIMER_LIVE_V2 = "timer_live_v2"
    const val CHANNEL_TIMER_DONE_V2 = "timer_done_v2"
    const val CHANNEL_DIGEST_V2 = "digest_v2"
    const val CHANNEL_QUIET_V2 = "quiet_v2"
    const val CHANNEL_STATUS_V2 = "status_v2"

    private val LEGACY_V1_CHANNELS = listOf(
        AlarmConstants.CHANNEL_REMINDER,
        AlarmConstants.CHANNEL_ALARM,
        AlarmConstants.CHANNEL_TIMER_LIVE,
    )

    /**
     * Ensures all 3 groups and 9 v2 channels exist and cleans up legacy v1 channels.
     * @return true if any legacy v1 channel was removed during this call (used to trigger the
     * one-time "提醒声音设置已重置" upgrade notice).
     */
    fun ensureChannels(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)

        manager.createNotificationChannelGroups(
            listOf(
                NotificationChannelGroup(GROUP_REMINDERS, "提醒"),
                NotificationChannelGroup(GROUP_TIMERS, "计时"),
                NotificationChannelGroup(GROUP_OTHER, "其他"),
            ),
        )

        val notifSoundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val notifAudio = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val alarmSoundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: notifSoundUri
        val alarmAudio = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val channels = listOf(
            NotificationChannel(CHANNEL_REMINDER_V2, "到点提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                group = GROUP_REMINDERS
                description = "普通（仅通知）待办到点提醒"
                setSound(notifSoundUri, notifAudio)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 250L)
                enableLights(true)
                setShowBadge(true)
            },
            NotificationChannel(CHANNEL_CONFIRM_V2, "需确认催办", NotificationManager.IMPORTANCE_HIGH).apply {
                group = GROUP_REMINDERS
                description = "需确认待办的主提醒、重复催办与已错过通知"
                setSound(notifSoundUri, notifAudio)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 350L, 200L, 350L)
                enableLights(true)
                setShowBadge(true)
            },
            NotificationChannel(CHANNEL_ALARM_V2, "强提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                group = GROUP_REMINDERS
                description = "强提醒与全屏闹钟通知（铃声与振动由响铃服务统一控制，避免叠加）"
                setSound(null, null)
                enableVibration(false)
                enableLights(true)
                setShowBadge(true)
            },
            NotificationChannel(CHANNEL_DEADLINE_V2, "截止预警", NotificationManager.IMPORTANCE_DEFAULT).apply {
                group = GROUP_REMINDERS
                description = "截止日任务的提前预警通知"
                setSound(notifSoundUri, notifAudio)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 200L)
                setShowBadge(true)
            },
            NotificationChannel(CHANNEL_TIMER_LIVE_V2, "计时进行中", NotificationManager.IMPORTANCE_DEFAULT).apply {
                group = GROUP_TIMERS
                description = "进行中的倒计时实时进度（静音常驻，用于状态栏胶囊与超级岛）"
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
            },
            NotificationChannel(CHANNEL_TIMER_DONE_V2, "计时结束", NotificationManager.IMPORTANCE_HIGH).apply {
                group = GROUP_TIMERS
                description = "计时器到点与超时提醒"
                setSound(alarmSoundUri, alarmAudio)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 500L, 300L, 500L)
                enableLights(true)
                setShowBadge(true)
            },
            NotificationChannel(CHANNEL_DIGEST_V2, "每日汇总", NotificationManager.IMPORTANCE_DEFAULT).apply {
                group = GROUP_OTHER
                description = "每日待办汇总与开机/唤醒后的补发汇总"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(true)
            },
            NotificationChannel(CHANNEL_QUIET_V2, "免打扰期间的提醒", NotificationManager.IMPORTANCE_LOW).apply {
                group = GROUP_OTHER
                description = "免打扰时段内静默投递到通知栏的提醒"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
            NotificationChannel(CHANNEL_STATUS_V2, "提醒可靠性", NotificationManager.IMPORTANCE_LOW).apply {
                group = GROUP_OTHER
                description = "缺少关键提醒权限或渠道异常时的状态提示"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )

        manager.createNotificationChannels(channels)

        var removedLegacy = false
        for (legacyId in LEGACY_V1_CHANNELS) {
            if (manager.getNotificationChannel(legacyId) != null) {
                manager.deleteNotificationChannel(legacyId)
                removedLegacy = true
            }
        }
        return removedLegacy
    }

    fun inspectReminderChannels(context: Context): List<ChannelHealthInfo> {
        ensureChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        val specs = listOf(
            Triple(CHANNEL_REMINDER_V2, "到点提醒", Pair(NotificationManager.IMPORTANCE_HIGH, true)),
            Triple(CHANNEL_CONFIRM_V2, "需确认催办", Pair(NotificationManager.IMPORTANCE_HIGH, true)),
            Triple(CHANNEL_ALARM_V2, "强提醒", Pair(NotificationManager.IMPORTANCE_HIGH, false)),
            Triple(CHANNEL_DEADLINE_V2, "截止预警", Pair(NotificationManager.IMPORTANCE_DEFAULT, true)),
            Triple(CHANNEL_TIMER_DONE_V2, "计时结束", Pair(NotificationManager.IMPORTANCE_HIGH, true)),
        )
        return specs.map { (id, name, expectations) ->
            val ch = manager.getNotificationChannel(id)
            ChannelHealthInfo(
                channelId = id,
                displayName = name,
                importance = ch?.importance ?: NotificationManager.IMPORTANCE_NONE,
                expectedMinImportance = expectations.first,
                hasSound = ch?.sound != null,
                expectsSound = expectations.second,
                canBypassDnd = ch?.canBypassDnd() == true,
            )
        }
    }

    fun isAlarmChannelBypassingDnd(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        return manager.getNotificationChannel(CHANNEL_ALARM_V2)?.canBypassDnd() == true
    }

    fun isAlarmChannelHealthy(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        val ch = manager.getNotificationChannel(CHANNEL_ALARM_V2) ?: return false
        return ch.importance >= NotificationManager.IMPORTANCE_HIGH
    }
}
