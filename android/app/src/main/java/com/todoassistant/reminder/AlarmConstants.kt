package com.todoassistant.reminder

object AlarmConstants {
    const val LOG_TAG = "TodoAlarmSpike"
    const val PROD_LOG_TAG = "TodoReminder"

    const val CHANNEL_REMINDER = "todo_reminder_v1"
    const val CHANNEL_REMINDER_NAME = "提醒"

    const val CHANNEL_ALARM = "todo_alarm_v1"
    const val CHANNEL_ALARM_NAME = "强提醒"

    // M0 Spike actions (kept intact for Diagnostics & DebugScheduleReceiver)
    const val ACTION_ALARM_FIRE = "com.todoassistant.action.ALARM_FIRE"
    const val ACTION_ALARM_DONE = "com.todoassistant.action.ALARM_DONE"
    const val ACTION_ALARM_SNOOZE = "com.todoassistant.action.ALARM_SNOOZE"

    // M1 Production occurrence actions
    const val ACTION_OCCURRENCE_FIRE = "com.todoassistant.action.OCCURRENCE_FIRE"
    const val ACTION_OCCURRENCE_DONE = "com.todoassistant.action.OCCURRENCE_DONE"
    const val ACTION_OCCURRENCE_SNOOZE_10M = "com.todoassistant.action.OCCURRENCE_SNOOZE_10M"
    const val ACTION_OCCURRENCE_SNOOZE_1H = "com.todoassistant.action.OCCURRENCE_SNOOZE_1H"
    const val ACTION_OCCURRENCE_SNOOZE_TONIGHT = "com.todoassistant.action.OCCURRENCE_SNOOZE_TONIGHT"
    const val ACTION_OCCURRENCE_SKIP = "com.todoassistant.action.OCCURRENCE_SKIP"

    // M0 Spike extras
    const val EXTRA_ALARM_ID = "extra_alarm_id"
    const val EXTRA_LABEL = "extra_label"
    const val EXTRA_SCHEDULED_AT = "extra_scheduled_at"
    const val EXTRA_FIRED_AT = "extra_fired_at"
    const val EXTRA_DELAY_MS = "extra_delay_ms"
    const val EXTRA_STRONG_REMINDER = "extra_strong_reminder"
    const val EXTRA_WAS_COLD_START = "extra_was_cold_start"

    // M1 Production extras
    const val EXTRA_OCCURRENCE_ID = "extra_occurrence_id"
    const val EXTRA_IS_BACKUP = "extra_is_backup"
    const val EXTRA_EXPECTED_FIRE_AT = "extra_expected_fire_at"
    const val EXTRA_TITLE = "extra_title"
    const val EXTRA_SUBTITLE = "extra_subtitle"
    const val EXTRA_NOTES = "extra_notes"
    const val EXTRA_TIMEZONE = "extra_timezone"

    const val DEFAULT_SNOOZE_MINUTES = 10L
}
