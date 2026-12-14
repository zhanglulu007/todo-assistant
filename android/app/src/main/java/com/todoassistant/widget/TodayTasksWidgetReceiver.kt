package com.todoassistant.widget

import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver

/**
 * Standard free-resizable Today Tasks widget (default 3×3, resizable across 2×2 ~ 4×4).
 * Intentionally does NOT declare `miuiWidget="true"` because HyperOS 4 locks `miuiWidget`
 * receivers to fixed non-resizable sizes.
 */
class TodayTasksWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = TodayTasksWidget()
}

/**
 * Dedicated HyperOS 4 native stackable 2×2 Today Tasks widget (`miuiWidget="true"`, `itemFlags=32`).
 */
class TodayTasksStack2x2WidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = TodayTasksWidget()
}

/**
 * Dedicated HyperOS 4 native stackable 4×2 Today Tasks widget (`miuiWidget="true"`, `itemFlags=32`).
 */
class TodayTasksStack4x2WidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = TodayTasksWidget()
}
