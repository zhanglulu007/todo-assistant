package com.todoassistant.widget

import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver

/**
 * Keeps the v1.0 receiver class name so existing pinned timer widgets upgrade seamlessly to [TimerWidget].
 */
class TimerShortcutsWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = TimerWidget()
}
