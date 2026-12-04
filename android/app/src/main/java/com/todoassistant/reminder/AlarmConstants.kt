package com.todoassistant.reminder

object AlarmConstants {
    const val LOG_TAG = "TodoAlarmSpike"
    const val PROD_LOG_TAG = "TodoReminder"
    const val CALENDAR_LOG_TAG = "TodoCalendar"
    const val LIVE_TIMER_LOG_TAG = "TodoTimerLive"
    const val SUMMARY_LOG_TAG = "TodoMissedSummary"

    // Deprecated v1 channel IDs (deleted on upgrade by NotificationChannelRegistry)
    const val CHANNEL_REMINDER = "todo_reminder_v1"
    const val CHANNEL_REMINDER_NAME = "提醒"

    const val CHANNEL_ALARM = "todo_alarm_v1"
    const val CHANNEL_ALARM_NAME = "强提醒"

    const val CHANNEL_TIMER_LIVE = "todo_timer_live"
    const val CHANNEL_TIMER_LIVE_NAME = "计时器实时进度"

    // M0 Spike actions (kept intact for Developer Diagnostics & DebugScheduleReceiver)
    const val ACTION_ALARM_FIRE = "com.todoassistant.action.ALARM_FIRE"
    const val ACTION_ALARM_DONE = "com.todoassistant.action.ALARM_DONE"
    const val ACTION_ALARM_SNOOZE = "com.todoassistant.action.ALARM_SNOOZE"

    // Production occurrence actions
    const val ACTION_OCCURRENCE_FIRE = "com.todoassistant.action.OCCURRENCE_FIRE"
    const val ACTION_OCCURRENCE_DONE = "com.todoassistant.action.OCCURRENCE_DONE"
    const val ACTION_OCCURRENCE_SNOOZE_10M = "com.todoassistant.action.OCCURRENCE_SNOOZE_10M"
    const val ACTION_OCCURRENCE_SNOOZE_1H = "com.todoassistant.action.OCCURRENCE_SNOOZE_1H"
    const val ACTION_OCCURRENCE_SNOOZE_TONIGHT = "com.todoassistant.action.OCCURRENCE_SNOOZE_TONIGHT"
    const val ACTION_OCCURRENCE_SKIP = "com.todoassistant.action.OCCURRENCE_SKIP"
    const val ACTION_OCCURRENCE_ACKNOWLEDGE = "com.todoassistant.action.OCCURRENCE_ACKNOWLEDGE"
    const val ACTION_OCCURRENCE_DISMISSED = "com.todoassistant.action.OCCURRENCE_DISMISSED"
    const val ACTION_NOTIFIED_DIGEST_DISMISS_ALL = "com.todoassistant.action.NOTIFIED_DIGEST_DISMISS_ALL"
    const val ACTION_DND_DIGEST_DISMISS = "com.todoassistant.action.DND_DIGEST_DISMISS"
    const val ACTION_TIMER_EXTEND_5M = "com.todoassistant.action.TIMER_EXTEND_5M"
    const val ACTION_TIMER_EXTEND_10M = "com.todoassistant.action.TIMER_EXTEND_10M"
    const val ACTION_TIMER_PROGRESS_TICK = "com.todoassistant.action.TIMER_PROGRESS_TICK"
    const val ACTION_WIDGET_START_TIMER = "com.todoassistant.action.WIDGET_START_TIMER"
    const val ACTION_WIDGET_START_ADHOC_TIMER = "com.todoassistant.action.WIDGET_START_ADHOC_TIMER"

    const val EXTRA_TASK_ID = "extra_task_id"
    const val EXTRA_MINUTES = "extra_minutes"

    // Missed Summary & Test Reminder actions
    const val ACTION_MISSED_SUMMARY_FIRE = "com.todoassistant.action.MISSED_SUMMARY_FIRE"
    const val ACTION_TEST_REMINDER_FIRE = "com.todoassistant.action.TEST_REMINDER_FIRE"
    const val EXTRA_FORCE_TEST = "extra_force_test"

    const val MISSED_SUMMARY_NOTIFICATION_ID = 900_001
    const val TIMER_LIVE_NOTIFICATION_ID = 900_100

    // M0 Spike extras
    const val EXTRA_ALARM_ID = "extra_alarm_id"
    const val EXTRA_LABEL = "extra_label"
    const val EXTRA_SCHEDULED_AT = "extra_scheduled_at"
    const val EXTRA_FIRED_AT = "extra_fired_at"
    const val EXTRA_DELAY_MS = "extra_delay_ms"
    const val EXTRA_STRONG_REMINDER = "extra_strong_reminder"
    const val EXTRA_WAS_COLD_START = "extra_was_cold_start"

    // Production extras
    const val EXTRA_OCCURRENCE_ID = "extra_occurrence_id"
    const val EXTRA_IS_BACKUP = "extra_is_backup"
    const val EXTRA_EXPECTED_FIRE_AT = "extra_expected_fire_at"
    const val EXTRA_TITLE = "extra_title"
    const val EXTRA_SUBTITLE = "extra_subtitle"
    const val EXTRA_NOTES = "extra_notes"
    const val EXTRA_TIMEZONE = "extra_timezone"
    const val EXTRA_SILENT_ONLY = "extra_silent_only"
    const val EXTRA_VIBRATE_WHEN_SILENT = "extra_vibrate_when_silent"
    const val EXTRA_USE_FULL_SCREEN = "extra_use_full_screen"
    const val EXTRA_SUBTEXT_BADGE = "extra_subtext_badge"

    const val DEFAULT_SNOOZE_MINUTES = 10L
}
