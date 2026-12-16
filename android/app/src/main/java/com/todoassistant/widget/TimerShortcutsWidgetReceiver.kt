package com.todoassistant.widget

/**
 * Keeps the v1.0 receiver class name so existing pinned timer widgets upgrade seamlessly to native [TimerWidget].
 */
class TimerShortcutsWidgetReceiver : BaseNativeWidgetProvider() {

    override suspend fun updateWidgets(entryPoint: WidgetEntryPoint, appWidgetIds: IntArray) {
        entryPoint.widgetUpdater().updateTimerWidgets(appWidgetIds)
    }

    override suspend fun onWidgetsDeleted(entryPoint: WidgetEntryPoint, appWidgetIds: IntArray) {
        val prefs = entryPoint.preferencesRepository()
        for (id in appWidgetIds) {
            runCatching { prefs.clearTimerWidgetSelectedTemplateIds(id) }
        }
    }
}
