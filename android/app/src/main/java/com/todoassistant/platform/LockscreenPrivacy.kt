package com.todoassistant.platform

import android.app.Notification
import androidx.core.app.NotificationCompat
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.presentation.PresentationActionKind
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.domain.presentation.ReminderPresentation
import java.time.ZoneId

/**
 * T-B6 / 01 §4 (Decision D17):
 * Centralized 3-tier lockscreen notification privacy (`PUBLIC` / `PRIVATE` / `SECRET`),
 * per-type time-bearing redacted copy, action unlock authentication policy, and QS tile subtitle redaction.
 */
object LockscreenPrivacy {

    data class RedactedSummary(
        val title: String,
        val text: String,
    )

    fun notificationVisibility(privacyMode: String): Int = when (privacyMode) {
        DevicePreferencesRepository.LOCKSCREEN_PRIVACY_SECRET -> NotificationCompat.VISIBILITY_SECRET
        DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE -> NotificationCompat.VISIBILITY_PRIVATE
        else -> NotificationCompat.VISIBILITY_PUBLIC
    }

    fun platformVisibility(privacyMode: String): Int = when (privacyMode) {
        DevicePreferencesRepository.LOCKSCREEN_PRIVACY_SECRET -> Notification.VISIBILITY_SECRET
        DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE -> Notification.VISIBILITY_PRIVATE
        else -> Notification.VISIBILITY_PUBLIC
    }

    /**
     * Decision D17:
     * - In `PRIVATE` mode: ALL lockscreen actions require unlock (`setAuthenticationRequired(true)`).
     * - In `PUBLIC` mode: Done / Snooze / Extend / Acknowledge work without unlock;
     *   Open / Reschedule / Reopen always require unlock.
     */
    fun requiresAuthentication(
        privacyMode: String,
        actionKind: PresentationActionKind,
    ): Boolean {
        if (privacyMode == DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE ||
            privacyMode == DevicePreferencesRepository.LOCKSCREEN_PRIVACY_SECRET
        ) {
            return true
        }
        return when (actionKind) {
            PresentationActionKind.OPEN,
            PresentationActionKind.RESCHEDULE,
            PresentationActionKind.REOPEN,
            -> true

            PresentationActionKind.DONE,
            PresentationActionKind.EXTEND_5M,
            PresentationActionKind.EXTEND_10M,
            PresentationActionKind.SNOOZE_10M,
            PresentationActionKind.SNOOZE_1H,
            PresentationActionKind.SNOOZE_TONIGHT,
            PresentationActionKind.ACKNOWLEDGE,
            -> false
        }
    }

    fun redactedForKind(
        kind: PresentationKind?,
        timeEpochMs: Long?,
        zone: ZoneId = ZoneId.systemDefault(),
        count: Int = 1,
    ): RedactedSummary {
        val timeText = timeEpochMs?.let { ReminderPresentation.formatTime(it, zone) }
        return when (kind) {
            PresentationKind.ALARM_RINGING -> RedactedSummary(
                title = if (timeText != null) "强提醒 · $timeText" else "强提醒",
                text = "解锁后查看详情",
            )

            PresentationKind.NAGGING, PresentationKind.MISSED, PresentationKind.OVERDUE -> RedactedSummary(
                title = if (timeText != null) "需确认待办 · $timeText" else "需确认待办",
                text = "解锁后查看并处理",
            )

            PresentationKind.TIMER_RUNNING -> RedactedSummary(
                title = if (timeText != null) "计时进行中 · 至 $timeText" else "计时进行中",
                text = "解锁后查看计时名称",
            )

            PresentationKind.TIMER_OVERTIME -> RedactedSummary(
                title = if (timeText != null) "计时已到点 · 原定 $timeText" else "计时已到点",
                text = "解锁后查看详情",
            )

            PresentationKind.LEAD_WARNING -> RedactedSummary(
                title = if (timeText != null) "截止预警 · $timeText" else "截止预警",
                text = "解锁后查看详情",
            )

            else -> RedactedSummary(
                title = if (count > 1) "$count 条待办提醒" else if (timeText != null) "待办提醒 · $timeText" else "待办提醒",
                text = "解锁后查看详情",
            )
        }
    }

    /**
     * W2-19: Redacts QS tile subtitle on lockscreen when lockscreen privacy hides details.
     */
    fun redactTileSubtitle(
        privacyMode: String,
        isLocked: Boolean,
        fullSubtitle: String,
        redactedSubtitle: String,
    ): String {
        if (!isLocked) return fullSubtitle
        return when (privacyMode) {
            DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE,
            DevicePreferencesRepository.LOCKSCREEN_PRIVACY_SECRET,
            -> redactedSubtitle

            else -> fullSubtitle
        }
    }
}
