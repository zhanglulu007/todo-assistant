package com.todoassistant.domain

import com.nlf.calendar.util.HolidayUtil
import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.LocalDate

enum class DayCategory(val labelZh: String) {
    STATUTORY_HOLIDAY("法定节假日"),
    MAKEUP_WORKDAY("调休补班"),
    WORKDAY("工作日"),
    WEEKEND("周末"),
}

@Serializable
data class HolidayCalendarData(
    val version: Int = 1,
    val source: String = "",
    val years: List<Int> = emptyList(),
    val rest: List<String> = emptyList(),
    val work: List<String> = emptyList(),
)

/**
 * China statutory holiday & makeup-workday calendar implementing `spec/recurrence.md` §2.7.
 */
class HolidayCalendar(
    val coveredYears: Set<Int>,
    val restDates: Set<LocalDate>,
    val workDates: Set<LocalDate>,
) {
    /**
     * Exact priority from `spec/recurrence.md` §2.7:
     * 1. Bundled JSON `rest` -> false, `work` -> true.
     * 2. If `date.year` is NOT in `coveredYears`, fallback to 6tail `HolidayUtil.getHoliday(...)`.
     * 3. Default Mon–Fri -> true, Sat–Sun -> false.
     */
    fun isWorkday(date: LocalDate): Boolean {
        if (date in restDates) return false
        if (date in workDates) return true
        if (date.year !in coveredYears) {
            val fallback = runCatching {
                HolidayUtil.getHoliday(date.year, date.monthValue, date.dayOfMonth)
            }.getOrNull()
            if (fallback != null) {
                return fallback.isWork
            }
        }
        return date.dayOfWeek != DayOfWeek.SATURDAY && date.dayOfWeek != DayOfWeek.SUNDAY
    }

    fun dayCategory(date: LocalDate): DayCategory {
        if (date in restDates) return DayCategory.STATUTORY_HOLIDAY
        if (date in workDates) return DayCategory.MAKEUP_WORKDAY
        if (date.year !in coveredYears) {
            val fallback = runCatching {
                HolidayUtil.getHoliday(date.year, date.monthValue, date.dayOfMonth)
            }.getOrNull()
            if (fallback != null) {
                return if (fallback.isWork) DayCategory.MAKEUP_WORKDAY else DayCategory.STATUTORY_HOLIDAY
            }
        }
        return if (date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY) {
            DayCategory.WEEKEND
        } else {
            DayCategory.WORKDAY
        }
    }

    companion object {
        val EMPTY = HolidayCalendar(
            coveredYears = emptySet(),
            restDates = emptySet(),
            workDates = emptySet(),
        )

        fun fromJson(jsonString: String): HolidayCalendar {
            val data = TodoJson.json.decodeFromString<HolidayCalendarData>(jsonString)
            return HolidayCalendar(
                coveredYears = data.years.toSet(),
                restDates = data.rest.map { LocalDate.parse(it) }.toSet(),
                workDates = data.work.map { LocalDate.parse(it) }.toSet(),
            )
        }
    }
}
