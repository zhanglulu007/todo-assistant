package com.todoassistant.reminder

object AlarmConstants {
    const val LOG_TAG = "TodoAlarmSpike"

    const val CHANNEL_REMINDER = "todo_reminder_v1"
    const val CHANNEL_REMINDER_NAME = "提醒"

    const val ACTION_ALARM_FIRE = "com.todoassistant.action.ALARM_FIRE"
    const val ACTION_ALARM_DONE = "com.todoassistant.action.ALARM_DONE"
    const val ACTION_ALARM_SNOOZE = "com.todoassistant.action.ALARM_SNOOZE"

    const val EXTRA_ALARM_ID = "extra_alarm_id"
    const val EXTRA_LABEL = "extra_label"
    const val EXTRA_SCHEDULED_AT = "extra_scheduled_at"
    const val EXTRA_FIRED_AT = "extra_fired_at"
    const val EXTRA_DELAY_MS = "extra_delay_ms"
    const val EXTRA_STRONG_REMINDER = "extra_strong_reminder"
    const val EXTRA_WAS_COLD_START = "extra_was_cold_start"

    const val DEFAULT_SNOOZE_MINUTES = 10L
}
