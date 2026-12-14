package com.todoassistant.widget

import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.collection.intSetOf
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.updateAll
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class WidgetUpdater @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val _refreshTickFlow = MutableStateFlow(0L)

    /**
     * Emits the latest refresh epoch-ms whenever [updateAllWidgets] runs, guaranteeing Glance
     * sessions recompose with a fresh timestamp (for HyperOS minute-text countdowns & midnight rollover).
     */
    val refreshTickFlow: StateFlow<Long> = _refreshTickFlow.asStateFlow()

    suspend fun updateAllWidgets() = withContext(Dispatchers.IO) {
        _refreshTickFlow.value = System.currentTimeMillis()
        runCatching {
            TodayTasksWidget().updateAll(context)
        }.onFailure { err ->
            Log.w(TAG, "TODAY_WIDGET_UPDATE_ERROR err=${err.message}")
        }
        runCatching {
            TimerWidget().updateAll(context)
        }.onFailure { err ->
            Log.w(TAG, "TIMER_WIDGET_UPDATE_ERROR err=${err.message}")
        }
        runCatching {
            QuickAddWidget().updateAll(context)
        }.onFailure { err ->
            Log.w(TAG, "QUICKADD_WIDGET_UPDATE_ERROR err=${err.message}")
        }
    }

    /**
     * Registers Glance 1.2 generated widget previews for Android 15+ (API 35+) widget pickers (`01 §8.6`).
     */
    suspend fun registerWidgetPreviews() = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return@withContext
        val manager = GlanceAppWidgetManager(context)
        val categories = intSetOf(AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN)
        runCatching {
            manager.setWidgetPreviews(
                receiver = TodayTasksWidgetReceiver::class,
                widgetCategories = categories,
            )
        }.onFailure { err ->
            Log.w(TAG, "TODAY_WIDGET_PREVIEW_ERROR err=${err.message}")
        }
        runCatching {
            manager.setWidgetPreviews(
                receiver = TodayTasksStack2x2WidgetReceiver::class,
                widgetCategories = categories,
            )
        }.onFailure { err ->
            Log.w(TAG, "TODAY_STACK_2X2_PREVIEW_ERROR err=${err.message}")
        }
        runCatching {
            manager.setWidgetPreviews(
                receiver = TodayTasksStack4x2WidgetReceiver::class,
                widgetCategories = categories,
            )
        }.onFailure { err ->
            Log.w(TAG, "TODAY_STACK_4X2_PREVIEW_ERROR err=${err.message}")
        }
        runCatching {
            manager.setWidgetPreviews(
                receiver = TimerShortcutsWidgetReceiver::class,
                widgetCategories = categories,
            )
        }.onFailure { err ->
            Log.w(TAG, "TIMER_WIDGET_PREVIEW_ERROR err=${err.message}")
        }
        runCatching {
            manager.setWidgetPreviews(
                receiver = QuickAddWidgetReceiver::class,
                widgetCategories = categories,
            )
        }.onFailure { err ->
            Log.w(TAG, "QUICKADD_WIDGET_PREVIEW_ERROR err=${err.message}")
        }
    }

    companion object {
        private const val TAG = "TodoWidgets"
    }
}
