package com.todoassistant.reminder.notify

import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.util.Log
import com.todoassistant.R
import com.todoassistant.reminder.AlarmConstants

enum class ChannelBypassUpdateResult {
    UPDATED,
    MISSING_POLICY_ACCESS,
    LOCKED_BY_USER_SETTINGS,
}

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
 * v1.2 Notification Channel Registry (`docs/android-v1.2/01-系统集成界面设计.md` §1, Decisions D10/D12/D13).
 *
 * IRON RULES (verified via SP-1 / SP-2 on HyperOS 4.0):
 * 1. NEVER delete or recreate any existing `*_v2` channel (doing so resets HyperOS floating & lockscreen toggles to OFF).
 * 2. ALWAYS inspect `manager.getNotificationChannel(id)` first and preserve `existing.canBypassDnd() == true`
 *    so calling `createNotificationChannels()` while holding `ACCESS_NOTIFICATION_POLICY` never resets bypassDnd back to false.
 * 3. Only on fresh install (`existing == null`), bind `alarm_v2` to `res/raw/silence_1s.wav` (`USAGE_ALARM`)
 *    so HyperOS does not backfill the system default notification tone on `alarm_v2`.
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

    val ALL_V2_CHANNEL_IDS: List<String> = listOf(
        CHANNEL_REMINDER_V2,
        CHANNEL_CONFIRM_V2,
        CHANNEL_ALARM_V2,
        CHANNEL_DEADLINE_V2,
        CHANNEL_TIMER_LIVE_V2,
        CHANNEL_TIMER_DONE_V2,
        CHANNEL_DIGEST_V2,
        CHANNEL_QUIET_V2,
        CHANNEL_STATUS_V2,
    )

    private val LEGACY_V1_CHANNELS = listOf(
        AlarmConstants.CHANNEL_REMINDER,
        AlarmConstants.CHANNEL_ALARM,
        AlarmConstants.CHANNEL_TIMER_LIVE,
    )

    /**
     * Pure helper (unit-tested in `NotificationChannelRegistryTest`):
     * When updating channels without an explicit user toggle, strictly preserve an already-enabled bypassDnd flag.
     */
    fun resolveInheritedBypassDnd(
        existingBypassDnd: Boolean,
        explicitOverride: Boolean? = null,
    ): Boolean = explicitOverride ?: existingBypassDnd

    /**
     * Ensures all 3 groups and 9 existing `*_v2` channels exist in-place, preserving user bypassDnd
     * and HyperOS floating/lockscreen grants, and cleans up legacy v1 channels only.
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

        val silenceWavUri = Uri.parse("android.resource://${context.packageName}/${R.raw.silence_1s}")

        fun buildPreservingExisting(
            id: String,
            name: String,
            importance: Int,
            configureFresh: NotificationChannel.(existing: NotificationChannel?) -> Unit,
        ): NotificationChannel {
            val existing = manager.getNotificationChannel(id)
            return NotificationChannel(id, name, importance).apply {
                configureFresh(existing)
                // SP-2 / D12 Iron Rule: Never overwrite an enabled bypassDnd back to false!
                if (resolveInheritedBypassDnd(existingBypassDnd = existing?.canBypassDnd() == true)) {
                    setBypassDnd(true)
                }
            }
        }

        val channels = listOf(
            buildPreservingExisting(CHANNEL_REMINDER_V2, "到点提醒", NotificationManager.IMPORTANCE_HIGH) {
                group = GROUP_REMINDERS
                description = "普通（仅通知）待办到点提醒"
                setSound(notifSoundUri, notifAudio)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 250L)
                enableLights(true)
                setShowBadge(true)
            },
            buildPreservingExisting(CHANNEL_CONFIRM_V2, "需确认催办", NotificationManager.IMPORTANCE_HIGH) {
                group = GROUP_REMINDERS
                description = "需确认待办的主提醒、重复催办与已错过通知"
                setSound(notifSoundUri, notifAudio)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 350L, 200L, 350L)
                enableLights(true)
                setShowBadge(true)
            },
            buildPreservingExisting(CHANNEL_ALARM_V2, "强提醒", NotificationManager.IMPORTANCE_HIGH) { existing ->
                group = GROUP_REMINDERS
                description = "强提醒与全屏闹钟焦点通知（闹钟铃声与渐强振动由应用内独立播放，避免重叠）"
                if (existing == null) {
                    // Fresh install: bind 1s silence WAV (USAGE_ALARM) so HyperOS does not backfill default tone.
                    setSound(silenceWavUri, alarmAudio)
                } else {
                    // Existing upgrade: keep user's channel sound/locks untouched to protect HyperOS floating/lockscreen!
                    setSound(existing.sound, existing.audioAttributes)
                }
                enableVibration(false)
                enableLights(true)
                setShowBadge(true)
            },
            buildPreservingExisting(CHANNEL_DEADLINE_V2, "截止预警", NotificationManager.IMPORTANCE_DEFAULT) {
                group = GROUP_REMINDERS
                description = "截止日任务的提前预警通知"
                setSound(notifSoundUri, notifAudio)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 200L)
                setShowBadge(true)
            },
            buildPreservingExisting(CHANNEL_TIMER_LIVE_V2, "计时进行中", NotificationManager.IMPORTANCE_DEFAULT) {
                group = GROUP_TIMERS
                description = "进行中的倒计时实时进度（静音常驻，用于状态栏胶囊与超级岛）"
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
            },
            buildPreservingExisting(CHANNEL_TIMER_DONE_V2, "计时结束", NotificationManager.IMPORTANCE_HIGH) {
                group = GROUP_TIMERS
                description = "计时器到点与超时提醒"
                setSound(alarmSoundUri, alarmAudio)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 500L, 300L, 500L)
                enableLights(true)
                setShowBadge(true)
            },
            buildPreservingExisting(CHANNEL_DIGEST_V2, "每日与勿扰汇总", NotificationManager.IMPORTANCE_LOW) {
                group = GROUP_OTHER
                description = "每日未处理汇总、勿扰期间摘要与开机/唤醒后的补发汇总"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(true)
            },
            buildPreservingExisting(CHANNEL_QUIET_V2, "夜间静默与勿扰提醒", NotificationManager.IMPORTANCE_LOW) {
                group = GROUP_OTHER
                description = "夜间静默时段或系统勿扰期间静默投递到通知栏的提醒"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
            buildPreservingExisting(CHANNEL_STATUS_V2, "提醒可靠性", NotificationManager.IMPORTANCE_LOW) {
                group = GROUP_OTHER
                description = "缺少关键提醒权限或渠道异常时的状态提示"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )

        manager.createNotificationChannels(channels)

        // Only ever delete deprecated v1 channels — NEVER touch *_v2 channels!
        var removedLegacy = false
        for (legacyId in LEGACY_V1_CHANNELS) {
            if (manager.getNotificationChannel(legacyId) != null) {
                manager.deleteNotificationChannel(legacyId)
                removedLegacy = true
            }
        }
        return removedLegacy
    }

    /**
     * T-B3 / SP-2 / D13: Toggles `bypassDnd` in-place on an existing `*_v2` channel when
     * `ACCESS_NOTIFICATION_POLICY` has been granted by the user. Never deletes/recreates the channel.
     */
    fun setChannelBypassDnd(context: Context, channelId: String, bypass: Boolean): Boolean =
        setChannelBypassDndResult(context, channelId, bypass) == ChannelBypassUpdateResult.UPDATED

    fun setChannelBypassDndResult(context: Context, channelId: String, bypass: Boolean): ChannelBypassUpdateResult {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.isNotificationPolicyAccessGranted) return ChannelBypassUpdateResult.MISSING_POLICY_ACCESS
        ensureChannels(context)
        val existing = manager.getNotificationChannel(channelId) ?: return ChannelBypassUpdateResult.LOCKED_BY_USER_SETTINGS
        existing.setBypassDnd(bypass)
        manager.createNotificationChannel(existing)
        val verified = manager.getNotificationChannel(channelId)?.canBypassDnd() == bypass
        Log.i(AlarmConstants.PROD_LOG_TAG, "CHANNEL_BYPASS_DND channel=$channelId target=$bypass verified=$verified")
        return if (verified) {
            ChannelBypassUpdateResult.UPDATED
        } else {
            ChannelBypassUpdateResult.LOCKED_BY_USER_SETTINGS
        }
    }

    fun isChannelBypassingDnd(context: Context, channelId: String): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        return manager.getNotificationChannel(channelId)?.canBypassDnd() == true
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

    fun isAlarmChannelBypassingDnd(context: Context): Boolean =
        isChannelBypassingDnd(context, CHANNEL_ALARM_V2)

    fun isAlarmChannelHealthy(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        val ch = manager.getNotificationChannel(CHANNEL_ALARM_V2) ?: return false
        return ch.importance >= NotificationManager.IMPORTANCE_HIGH
    }
}
