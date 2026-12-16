package com.todoassistant.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Shared lightweight native [AppWidgetProvider] base that pushes XML RemoteViews directly via
 * [WidgetUpdater] inside a bounded `goAsync()` coroutine (<50ms, zero WorkManager SessionWorker).
 */
abstract class BaseNativeWidgetProvider : AppWidgetProvider() {

    protected abstract suspend fun updateWidgets(
        entryPoint: WidgetEntryPoint,
        appWidgetIds: IntArray,
    )

    protected open suspend fun onWidgetsDeleted(
        entryPoint: WidgetEntryPoint,
        appWidgetIds: IntArray,
    ) = Unit

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        if (appWidgetIds.isEmpty()) return
        runAsync(context) { entryPoint ->
            updateWidgets(entryPoint, appWidgetIds)
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        runAsync(context) { entryPoint ->
            updateWidgets(entryPoint, intArrayOf(appWidgetId))
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        if (appWidgetIds.isEmpty()) return
        runAsync(context) { entryPoint ->
            onWidgetsDeleted(entryPoint, appWidgetIds)
        }
    }

    private fun runAsync(
        context: Context,
        block: suspend (WidgetEntryPoint) -> Unit,
    ) {
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        providerScope.launch {
            try {
                withTimeoutOrNull(8_000L) {
                    val entryPoint = EntryPointAccessors.fromApplication(
                        appContext,
                        WidgetEntryPoint::class.java,
                    )
                    block(entryPoint)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private val providerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

/**
 * Standard free-resizable Today Tasks widget (default 3×3, resizable across 2×2 ~ 4×4).
 * Intentionally does NOT declare `miuiWidget="true"` because HyperOS 4 locks `miuiWidget`
 * receivers to fixed non-resizable sizes.
 */
class TodayTasksWidgetReceiver : BaseNativeWidgetProvider() {
    override suspend fun updateWidgets(entryPoint: WidgetEntryPoint, appWidgetIds: IntArray) {
        entryPoint.widgetUpdater().updateTodayWidgets(
            receiverClass = TodayTasksWidgetReceiver::class.java,
            appWidgetIds = appWidgetIds,
        )
    }
}

/**
 * Dedicated HyperOS 4 native stackable 2×2 Today Tasks widget (`miuiWidget="true"`, `itemFlags=32`).
 */
class TodayTasksStack2x2WidgetReceiver : BaseNativeWidgetProvider() {
    override suspend fun updateWidgets(entryPoint: WidgetEntryPoint, appWidgetIds: IntArray) {
        entryPoint.widgetUpdater().updateTodayWidgets(
            receiverClass = TodayTasksStack2x2WidgetReceiver::class.java,
            appWidgetIds = appWidgetIds,
        )
    }
}

/**
 * Dedicated HyperOS 4 native stackable 4×2 Today Tasks widget (`miuiWidget="true"`, `itemFlags=32`).
 */
class TodayTasksStack4x2WidgetReceiver : BaseNativeWidgetProvider() {
    override suspend fun updateWidgets(entryPoint: WidgetEntryPoint, appWidgetIds: IntArray) {
        entryPoint.widgetUpdater().updateTodayWidgets(
            receiverClass = TodayTasksStack4x2WidgetReceiver::class.java,
            appWidgetIds = appWidgetIds,
        )
    }
}
