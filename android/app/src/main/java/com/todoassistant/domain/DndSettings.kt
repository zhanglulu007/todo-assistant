package com.todoassistant.domain

/**
 * v1.2 Decision D9: How reminders should be delivered when Android system DND (Zen mode) is active.
 */
enum class DndStrategy(val wireName: String, val labelZh: String, val descriptionZh: String) {
    TIERED(
        wireName = "tiered",
        labelZh = "按级别分流（推荐）",
        descriptionZh = "仅通知静默单卡收敛，需确认轻振节流，强提醒照常响铃",
    ),
    ALL_SILENT(
        wireName = "all_silent",
        labelZh = "全部静默",
        descriptionZh = "所有提醒静默投递，强提醒不响铃仅置顶卡片",
    ),
    SYSTEM_DEFAULT(
        wireName = "system_default",
        labelZh = "不做调整（交给系统）",
        descriptionZh = "沿用常规渠道分配，是否放行完全由系统勿扰决定",
    ),
    ;

    companion object {
        fun fromWireName(raw: String?): DndStrategy =
            entries.firstOrNull { it.wireName.equals(raw?.trim(), ignoreCase = true) } ?: TIERED
    }
}

enum class DndConfirmMode(val wireName: String, val labelZh: String) {
    VIBRATE_ONLY("vibrate_only", "只轻振"),
    SILENT("silent", "完全静默"),
    ;

    companion object {
        fun fromWireName(raw: String?): DndConfirmMode =
            entries.firstOrNull { it.wireName.equals(raw?.trim(), ignoreCase = true) } ?: VIBRATE_ONLY
    }
}

enum class DndTimerDoneMode(val wireName: String, val labelZh: String) {
    RING_ALARM("ring_alarm", "照常响铃"),
    VIBRATE_ONLY("vibrate_only", "只轻振"),
    ;

    companion object {
        fun fromWireName(raw: String?): DndTimerDoneMode =
            entries.firstOrNull { it.wireName.equals(raw?.trim(), ignoreCase = true) } ?: RING_ALARM
    }
}

data class DndStrategySettings(
    val strategy: DndStrategy = DndStrategy.TIERED,
    val confirmMode: DndConfirmMode = DndConfirmMode.VIBRATE_ONLY,
    val confirmThrottleMinutes: Int = DEFAULT_CONFIRM_THROTTLE_MINUTES,
    val timerDoneMode: DndTimerDoneMode = DndTimerDoneMode.RING_ALARM,
    val digestOnDndEndEnabled: Boolean = true,
    val confirmNoAlarmClock: Boolean = false,
) {
    val isFirstOnlyThrottle: Boolean
        get() = confirmThrottleMinutes <= 0

    val safeThrottleMinutes: Int
        get() = if (confirmThrottleMinutes <= 0) 0 else confirmThrottleMinutes.coerceIn(5, 120)

    companion object {
        const val DEFAULT_CONFIRM_THROTTLE_MINUTES = 30
    }
}
