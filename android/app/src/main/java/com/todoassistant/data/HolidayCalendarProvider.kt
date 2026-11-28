package com.todoassistant.data

import android.content.Context
import android.util.Log
import com.todoassistant.domain.HolidayCalendar
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class HolidayCalendarProvider @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    val calendar: HolidayCalendar by lazy {
        runCatching {
            val raw = context.assets.open(ASSET_NAME).bufferedReader(Charsets.UTF_8).use { it.readText() }
            HolidayCalendar.fromJson(raw)
        }.onFailure { err ->
            Log.e(TAG, "Failed to load $ASSET_NAME, falling back to HolidayCalendar.EMPTY: ${err.message}", err)
        }.getOrDefault(HolidayCalendar.EMPTY)
    }

    companion object {
        private const val TAG = "HolidayCalendarProvider"
        private const val ASSET_NAME = "holidays_cn.json"
    }
}
