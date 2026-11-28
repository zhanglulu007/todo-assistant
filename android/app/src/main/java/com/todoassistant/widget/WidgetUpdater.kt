package com.todoassistant.widget

import android.content.Context
import android.util.Log
import androidx.glance.appwidget.updateAll
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class WidgetUpdater @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    suspend fun updateAllWidgets() = withContext(Dispatchers.IO) {
        runCatching {
            TodayTasksWidget().updateAll(context)
        }.onFailure { err ->
            Log.w(TAG, "TODAY_WIDGET_UPDATE_ERROR err=${err.message}")
        }
        runCatching {
            TimerShortcutsWidget().updateAll(context)
        }.onFailure { err ->
            Log.w(TAG, "TIMER_WIDGET_UPDATE_ERROR err=${err.message}")
        }
    }

    companion object {
        private const val TAG = "TodoWidgets"
    }
}
