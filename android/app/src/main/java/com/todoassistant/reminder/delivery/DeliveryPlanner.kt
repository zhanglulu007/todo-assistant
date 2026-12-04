package com.todoassistant.reminder.delivery

import com.todoassistant.domain.AckMode
import com.todoassistant.domain.DndConfirmMode
import com.todoassistant.domain.DndStrategy
import com.todoassistant.domain.DndStrategySettings
import com.todoassistant.domain.DndTimerDoneMode
import com.todoassistant.platform.dnd.DndSnapshot
import com.todoassistant.reminder.notify.NotificationChannelRegistry

enum class AlertLevel {
    SOUND_AND_VIBRATE,
    VIBRATE_PULSE_ONLY,
    SILENT,
}

enum class DeliveryTriggerKind {
    NORMAL_NOTIFY,
    DEADLINE_LEAD,
    CONFIRM_MAIN,
    CONFIRM_NAG,
    ALARM_MAIN,
    TIMER_DONE_CONFIRM,
    TIMER_DONE_ALARM,
    TIMER_AUTO_DONE_NOTIFY,
}

data class DeliveryPlan(
    val channelId: String,
    val category: String,
    val alertLevel: AlertLevel,
    val mergeIntoNotifiedDigest: Boolean,
    val useRingerService: Boolean,
    val requestPromotedOngoing: Boolean,
    val useFullScreen: Boolean,
    val onlyAlertOnce: Boolean,
    val countInDndDigest: Boolean,
    val suppressChannelSound: Boolean,
    val subTextBadge: String? = null,
    val reason: String,
)

/**
 * T-B2 / 02 §4.2–4.4: Pure JVM notification delivery planner.
 * Priority: App Night Quiet Hours (`appQuietHoursSuppressed`) > System DND (`dnd.active`) > Normal.
 * NEVER modifies business state machine or `nextFireAtMs` on system DND.
 * ALWAYS targets existing `*_v2` channels (never creates `*_v3` channels per SP-1/D12).
 */
object DeliveryPlanner {

    // Mirror Notification category string constants for pure JVM unit tests.
    const val CATEGORY_ALARM = "alarm"
    const val CATEGORY_REMINDER = "reminder"
    const val CATEGORY_EVENT = "event"

    fun plan(
        kind: DeliveryTriggerKind,
        ackMode: AckMode,
        appQuietHoursSuppressed: Boolean,
        dnd: DndSnapshot,
        settings: DndStrategySettings,
        nowMs: Long,
        nagCount: Int = 1,
        nagMaxCount: Int = 6,
        lastDndVibrateAtMs: Long? = null,
    ): DeliveryPlan {
        // 1. Highest priority: App-level Night Quiet Hours (Decision D5 / D18)
        if (appQuietHoursSuppressed) {
            val isConfirm = kind == DeliveryTriggerKind.CONFIRM_MAIN || kind == DeliveryTriggerKind.CONFIRM_NAG
            val isAlarm = kind == DeliveryTriggerKind.ALARM_MAIN || kind == DeliveryTriggerKind.TIMER_DONE_ALARM
            val isTimer = kind == DeliveryTriggerKind.TIMER_DONE_CONFIRM || kind == DeliveryTriggerKind.TIMER_AUTO_DONE_NOTIFY
            return DeliveryPlan(
                channelId = NotificationChannelRegistry.CHANNEL_QUIET_V2,
                category = CATEGORY_EVENT,
                alertLevel = AlertLevel.SILENT,
                mergeIntoNotifiedDigest = !isConfirm && !isAlarm && !isTimer,
                useRingerService = false,
                requestPromotedOngoing = false,
                useFullScreen = false,
                onlyAlertOnce = true,
                countInDndDigest = false,
                suppressChannelSound = true,
                subTextBadge = "夜间静默",
                reason = "app_night_quiet_hours",
            )
        }

        // 2. Normal mode (System DND OFF) OR user chose SYSTEM_DEFAULT ("不做调整")
        if (!dnd.active || settings.strategy == DndStrategy.SYSTEM_DEFAULT) {
            val reasonPrefix = if (!dnd.active) "normal" else "dnd_system_default"
            return planNormalOrSystemDefault(kind, dnd, reasonPrefix)
        }

        // 3. System DND active + ALL_SILENT ("全部静默")
        if (settings.strategy == DndStrategy.ALL_SILENT) {
            return planAllSilent(kind)
        }

        // 4. System DND active + TIERED ("按级别分流", recommended default per Decision D9)
        return planTieredDnd(
            kind = kind,
            dnd = dnd,
            settings = settings,
            nowMs = nowMs,
            nagCount = nagCount,
            nagMaxCount = nagMaxCount,
            lastDndVibrateAtMs = lastDndVibrateAtMs,
        )
    }

    private fun planNormalOrSystemDefault(
        kind: DeliveryTriggerKind,
        dnd: DndSnapshot,
        reasonPrefix: String,
    ): DeliveryPlan = when (kind) {
        DeliveryTriggerKind.NORMAL_NOTIFY -> DeliveryPlan(
            channelId = NotificationChannelRegistry.CHANNEL_REMINDER_V2,
            category = CATEGORY_REMINDER,
            alertLevel = AlertLevel.SOUND_AND_VIBRATE,
            mergeIntoNotifiedDigest = true,
            useRingerService = false,
            requestPromotedOngoing = false,
            useFullScreen = false,
            onlyAlertOnce = false,
            countInDndDigest = false,
            suppressChannelSound = false,
            reason = "${reasonPrefix}_notify",
        )

        DeliveryTriggerKind.DEADLINE_LEAD -> DeliveryPlan(
            channelId = NotificationChannelRegistry.CHANNEL_DEADLINE_V2,
            category = CATEGORY_REMINDER,
            alertLevel = AlertLevel.SOUND_AND_VIBRATE,
            mergeIntoNotifiedDigest = true,
            useRingerService = false,
            requestPromotedOngoing = false,
            useFullScreen = false,
            onlyAlertOnce = false,
            countInDndDigest = false,
            suppressChannelSound = false,
            reason = "${reasonPrefix}_deadline_lead",
        )

        DeliveryTriggerKind.CONFIRM_MAIN, DeliveryTriggerKind.CONFIRM_NAG -> DeliveryPlan(
            channelId = NotificationChannelRegistry.CHANNEL_CONFIRM_V2,
            category = CATEGORY_REMINDER,
            alertLevel = AlertLevel.SOUND_AND_VIBRATE,
            mergeIntoNotifiedDigest = false,
            useRingerService = false,
            requestPromotedOngoing = false,
            useFullScreen = false,
            onlyAlertOnce = false,
            countInDndDigest = false,
            suppressChannelSound = false,
            reason = "${reasonPrefix}_confirm",
        )

        DeliveryTriggerKind.ALARM_MAIN, DeliveryTriggerKind.TIMER_DONE_ALARM -> DeliveryPlan(
            channelId = NotificationChannelRegistry.CHANNEL_ALARM_V2,
            category = CATEGORY_ALARM,
            alertLevel = if (dnd.canStrongAlarmAudiblyRing) AlertLevel.SOUND_AND_VIBRATE else AlertLevel.SILENT,
            mergeIntoNotifiedDigest = false,
            useRingerService = true,
            requestPromotedOngoing = true,
            useFullScreen = true,
            onlyAlertOnce = false,
            countInDndDigest = false,
            suppressChannelSound = false,
            reason = if (dnd.canStrongAlarmAudiblyRing) "${reasonPrefix}_alarm" else "${reasonPrefix}_alarm_muted_degraded",
        )

        DeliveryTriggerKind.TIMER_DONE_CONFIRM -> DeliveryPlan(
            channelId = NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2,
            category = CATEGORY_ALARM,
            alertLevel = AlertLevel.SOUND_AND_VIBRATE,
            mergeIntoNotifiedDigest = false,
            useRingerService = false,
            requestPromotedOngoing = true,
            useFullScreen = false,
            onlyAlertOnce = false,
            countInDndDigest = false,
            suppressChannelSound = false,
            reason = "${reasonPrefix}_timer_done_confirm",
        )

        DeliveryTriggerKind.TIMER_AUTO_DONE_NOTIFY -> DeliveryPlan(
            channelId = NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2,
            category = CATEGORY_REMINDER,
            alertLevel = AlertLevel.SOUND_AND_VIBRATE,
            mergeIntoNotifiedDigest = false,
            useRingerService = false,
            requestPromotedOngoing = false,
            useFullScreen = false,
            onlyAlertOnce = false,
            countInDndDigest = false,
            suppressChannelSound = false,
            reason = "${reasonPrefix}_timer_auto_done",
        )
    }

    private fun planAllSilent(kind: DeliveryTriggerKind): DeliveryPlan = when (kind) {
        DeliveryTriggerKind.NORMAL_NOTIFY,
        DeliveryTriggerKind.DEADLINE_LEAD,
        -> DeliveryPlan(
            channelId = NotificationChannelRegistry.CHANNEL_QUIET_V2,
            category = CATEGORY_EVENT,
            alertLevel = AlertLevel.SILENT,
            mergeIntoNotifiedDigest = true,
            useRingerService = false,
            requestPromotedOngoing = false,
            useFullScreen = false,
            onlyAlertOnce = true,
            countInDndDigest = true,
            suppressChannelSound = true,
            subTextBadge = "勿扰静默",
            reason = "dnd_all_silent_info",
        )

        DeliveryTriggerKind.CONFIRM_MAIN,
        DeliveryTriggerKind.CONFIRM_NAG,
        -> DeliveryPlan(
            channelId = NotificationChannelRegistry.CHANNEL_CONFIRM_V2,
            category = CATEGORY_EVENT,
            alertLevel = AlertLevel.SILENT,
            mergeIntoNotifiedDigest = false,
            useRingerService = false,
            requestPromotedOngoing = false,
            useFullScreen = false,
            onlyAlertOnce = true,
            countInDndDigest = true,
            suppressChannelSound = true,
            subTextBadge = "勿扰静默",
            reason = "dnd_all_silent_confirm",
        )

        DeliveryTriggerKind.ALARM_MAIN,
        DeliveryTriggerKind.TIMER_DONE_ALARM,
        -> DeliveryPlan(
            channelId = NotificationChannelRegistry.CHANNEL_ALARM_V2,
            category = CATEGORY_ALARM,
            alertLevel = AlertLevel.SILENT,
            mergeIntoNotifiedDigest = false,
            useRingerService = true, // Show A2 promoted focus card silently without audio or screen-wake
            requestPromotedOngoing = true,
            useFullScreen = false,
            onlyAlertOnce = true,
            countInDndDigest = true,
            suppressChannelSound = true,
            subTextBadge = "勿扰静默",
            reason = "dnd_all_silent_alarm",
        )

        DeliveryTriggerKind.TIMER_DONE_CONFIRM -> DeliveryPlan(
            channelId = NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2,
            category = CATEGORY_EVENT,
            alertLevel = AlertLevel.SILENT,
            mergeIntoNotifiedDigest = false,
            useRingerService = false,
            requestPromotedOngoing = true,
            useFullScreen = false,
            onlyAlertOnce = true,
            countInDndDigest = true,
            suppressChannelSound = true,
            subTextBadge = "勿扰静默",
            reason = "dnd_all_silent_timer_done",
        )

        DeliveryTriggerKind.TIMER_AUTO_DONE_NOTIFY -> DeliveryPlan(
            channelId = NotificationChannelRegistry.CHANNEL_QUIET_V2,
            category = CATEGORY_EVENT,
            alertLevel = AlertLevel.SILENT,
            mergeIntoNotifiedDigest = true,
            useRingerService = false,
            requestPromotedOngoing = false,
            useFullScreen = false,
            onlyAlertOnce = true,
            countInDndDigest = true,
            suppressChannelSound = true,
            subTextBadge = "勿扰静默",
            reason = "dnd_all_silent_timer_auto_done",
        )
    }

    private fun planTieredDnd(
        kind: DeliveryTriggerKind,
        dnd: DndSnapshot,
        settings: DndStrategySettings,
        nowMs: Long,
        nagCount: Int,
        nagMaxCount: Int,
        lastDndVibrateAtMs: Long?,
    ): DeliveryPlan = when (kind) {
        // N1 Notify & N4 Deadline Lead -> quiet_v2 single digest card, never rings in DND
        DeliveryTriggerKind.NORMAL_NOTIFY,
        DeliveryTriggerKind.DEADLINE_LEAD,
        -> DeliveryPlan(
            channelId = NotificationChannelRegistry.CHANNEL_QUIET_V2,
            category = CATEGORY_EVENT,
            alertLevel = AlertLevel.SILENT,
            mergeIntoNotifiedDigest = true,
            useRingerService = false,
            requestPromotedOngoing = false,
            useFullScreen = false,
            onlyAlertOnce = true,
            countInDndDigest = true,
            suppressChannelSound = true,
            subTextBadge = "勿扰静默",
            reason = "dnd_tiered_info_silent",
        )

        // N2 Confirm Main / Nag -> existing confirm_v2 ongoing card + optional throttled pulse vibrate
        DeliveryTriggerKind.CONFIRM_MAIN,
        DeliveryTriggerKind.CONFIRM_NAG,
        -> {
            if (settings.confirmMode == DndConfirmMode.SILENT) {
                DeliveryPlan(
                    channelId = NotificationChannelRegistry.CHANNEL_CONFIRM_V2,
                    category = CATEGORY_EVENT,
                    alertLevel = AlertLevel.SILENT,
                    mergeIntoNotifiedDigest = false,
                    useRingerService = false,
                    requestPromotedOngoing = false,
                    useFullScreen = false,
                    onlyAlertOnce = true,
                    countInDndDigest = true,
                    suppressChannelSound = true,
                    subTextBadge = "勿扰静默",
                    reason = "dnd_tiered_confirm_silent",
                )
            } else {
                val isFirst = kind == DeliveryTriggerKind.CONFIRM_MAIN || nagCount <= 1
                val isFinal = nagMaxCount > 0 && nagCount >= nagMaxCount
                val throttleMs = settings.safeThrottleMinutes * 60_000L
                val elapsedSinceLast = if (lastDndVibrateAtMs == null || lastDndVibrateAtMs <= 0L) {
                    Long.MAX_VALUE
                } else {
                    (nowMs - lastDndVibrateAtMs).coerceAtLeast(0L)
                }
                val shouldVibrate = isFirst || isFinal || (
                    !settings.isFirstOnlyThrottle && elapsedSinceLast >= throttleMs
                )
                val category = if (NotificationChannelRegistry.CHANNEL_CONFIRM_V2 in dnd.bypassChannels) {
                    CATEGORY_REMINDER
                } else {
                    CATEGORY_EVENT
                }
                DeliveryPlan(
                    channelId = NotificationChannelRegistry.CHANNEL_CONFIRM_V2,
                    category = category,
                    alertLevel = if (shouldVibrate) AlertLevel.VIBRATE_PULSE_ONLY else AlertLevel.SILENT,
                    mergeIntoNotifiedDigest = false,
                    useRingerService = false,
                    requestPromotedOngoing = false,
                    useFullScreen = false,
                    onlyAlertOnce = true, // Always suppress confirm_v2 channel sound; ReminderHapticsPlayer pulses when shouldVibrate!
                    countInDndDigest = true,
                    suppressChannelSound = true,
                    subTextBadge = if (shouldVibrate) "勿扰轻振" else "勿扰静默",
                    reason = if (shouldVibrate) "dnd_tiered_confirm_vibrate" else "dnd_tiered_confirm_throttled",
                )
            }
        }

        // N3 Strong Alarm -> ring normally if system allows alarms + A2 promoted focus card; else degraded silent alert
        DeliveryTriggerKind.ALARM_MAIN,
        DeliveryTriggerKind.TIMER_DONE_ALARM,
        -> DeliveryPlan(
            channelId = NotificationChannelRegistry.CHANNEL_ALARM_V2,
            category = CATEGORY_ALARM,
            alertLevel = if (dnd.canStrongAlarmAudiblyRing) AlertLevel.SOUND_AND_VIBRATE else AlertLevel.SILENT,
            mergeIntoNotifiedDigest = false,
            useRingerService = true,
            requestPromotedOngoing = true,
            useFullScreen = true,
            onlyAlertOnce = false,
            countInDndDigest = !dnd.canStrongAlarmAudiblyRing,
            suppressChannelSound = false,
            subTextBadge = if (dnd.canStrongAlarmAudiblyRing) null else "已被系统静音",
            reason = if (dnd.canStrongAlarmAudiblyRing) "dnd_alarm_allowed" else "dnd_alarm_muted_degraded",
        )

        // N5 Timer Done (CONFIRM)
        DeliveryTriggerKind.TIMER_DONE_CONFIRM -> {
            if (settings.timerDoneMode == DndTimerDoneMode.VIBRATE_ONLY) {
                DeliveryPlan(
                    channelId = NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2,
                    category = CATEGORY_ALARM,
                    alertLevel = AlertLevel.VIBRATE_PULSE_ONLY,
                    mergeIntoNotifiedDigest = false,
                    useRingerService = false,
                    requestPromotedOngoing = true,
                    useFullScreen = false,
                    onlyAlertOnce = true,
                    countInDndDigest = false,
                    suppressChannelSound = true,
                    subTextBadge = "勿扰轻振",
                    reason = "dnd_tiered_timer_done_vibrate",
                )
            } else {
                DeliveryPlan(
                    channelId = NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2,
                    category = CATEGORY_ALARM,
                    alertLevel = if (dnd.canStrongAlarmAudiblyRing) AlertLevel.SOUND_AND_VIBRATE else AlertLevel.SILENT,
                    mergeIntoNotifiedDigest = false,
                    useRingerService = false,
                    requestPromotedOngoing = true,
                    useFullScreen = false,
                    onlyAlertOnce = false,
                    countInDndDigest = false,
                    suppressChannelSound = false,
                    reason = if (dnd.canStrongAlarmAudiblyRing) "dnd_tiered_timer_done_ring" else "dnd_tiered_timer_done_muted",
                )
            }
        }

        // D3 Notify Timer Auto-Done -> quiet_v2 single digest card in DND
        DeliveryTriggerKind.TIMER_AUTO_DONE_NOTIFY -> DeliveryPlan(
            channelId = NotificationChannelRegistry.CHANNEL_QUIET_V2,
            category = CATEGORY_EVENT,
            alertLevel = AlertLevel.SILENT,
            mergeIntoNotifiedDigest = true,
            useRingerService = false,
            requestPromotedOngoing = false,
            useFullScreen = false,
            onlyAlertOnce = true,
            countInDndDigest = true,
            suppressChannelSound = true,
            subTextBadge = "勿扰静默",
            reason = "dnd_tiered_timer_auto_done_silent",
        )
    }
}
