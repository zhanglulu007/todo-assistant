package com.todoassistant.widget

class QuickAddWidgetReceiver : BaseNativeWidgetProvider() {
    override suspend fun updateWidgets(entryPoint: WidgetEntryPoint, appWidgetIds: IntArray) {
        entryPoint.widgetUpdater().updateQuickAddWidgets(appWidgetIds)
    }
}
