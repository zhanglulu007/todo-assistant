package com.todoassistant.domain

import com.nlf.calendar.Lunar
import com.nlf.calendar.LunarMonth
import com.nlf.calendar.LunarYear
import org.dmfs.rfc5545.DateTime
import org.dmfs.rfc5545.recur.RecurrenceRule
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone

/**
 * Pure Kotlin recurrence engine implementing `spec/recurrence.md` §1–§2.
 */
object RecurrenceEngine {

    private const val MAX_RRULE_ITERATIONS = 200_000
    private const val LEAD_RECENT_GRACE_MS = 5 * 60_000L

    fun makeOccurrenceId(
        taskId: String,
        triggerType: TriggerType,
        scheduledAtMs: Long?,
    ): String = if (triggerType == TriggerType.INBOX) {
        "$taskId@inbox"
    } else {
        val ts = requireNotNull(scheduledAtMs) {
            "scheduledAtMs must not be null for triggerType=${triggerType.wireName}"
        }
        "$taskId@$ts"
    }

    fun expand(
        task: Task,
        windowStartMs: Long,
        windowEndMs: Long,
        holidays: HolidayCalendar,
    ): List<Long> {
        if (windowEndMs < windowStartMs) return emptyList()
        return when (task.triggerType) {
            TriggerType.ONCE, TriggerType.DEADLINE -> {
                val due = task.dueAtMs
                if (due != null && due in windowStartMs..windowEndMs) listOf(due) else emptyList()
            }

            TriggerType.TIMER, TriggerType.INTERVAL, TriggerType.INBOX -> emptyList()

            TriggerType.RRULE -> expandRrule(task, windowStartMs, windowEndMs)

            TriggerType.LUNAR -> expandLunar(task, windowStartMs, windowEndMs)

            TriggerType.WORKDAY -> expandWorkday(task, windowStartMs, windowEndMs, holidays)
        }
    }

    fun computeNextIntervalMs(
        intervalDays: Int,
        timeOfDayMinutes: Int?,
        timezone: String,
        completedAtMs: Long,
        fallbackDueAtMs: Long? = null,
    ): Long {
        require(intervalDays >= 1) { "intervalDays must be >= 1, got $intervalDays" }
        val zoneId = safeZoneId(timezone)
        val completedDate = Instant.ofEpochMilli(completedAtMs).atZone(zoneId).toLocalDate()
        val nextDate = completedDate.plusDays(intervalDays.toLong())
        val wallMinutes = timeOfDayMinutes
            ?: fallbackDueAtMs?.let {
                val zdt = Instant.ofEpochMilli(it).atZone(zoneId)
                zdt.hour * 60 + zdt.minute
            }
            ?: 540
        return combineLocalDateAndMinutes(nextDate, wallMinutes.coerceIn(0, 1439), zoneId)
    }

    /**
     * Ascending timeline of lead reminder fire times followed by `dueAtMs` (`spec/recurrence.md` §2.5).
     */
    fun computeDeadlineFireTimes(
        dueAtMs: Long,
        leadRemindersMinutes: List<Int>,
    ): List<Long> {
        val normalizedLeads = normalizeLeadReminders(leadRemindersMinutes)
        return normalizedLeads.map { minutes -> dueAtMs - minutes * 60_000L } + dueAtMs
    }

    fun normalizeLeadReminders(leadRemindersMinutes: List<Int>): List<Int> =
        leadRemindersMinutes.filter { it > 0 }.distinct().sortedDescending()

    fun computeInitialDeadlineNextFireAt(
        dueAtMs: Long,
        leadRemindersMinutes: List<Int>,
        firedLeadMinutes: Set<Int> = emptySet(),
        nowMs: Long,
    ): Long {
        val unfiredLeadTimes = normalizeLeadReminders(leadRemindersMinutes)
            .filter { it !in firedLeadMinutes }
            .map { dueAtMs - it * 60_000L } // ascending timestamps

        val earliestFutureLead = unfiredLeadTimes.firstOrNull { it > nowMs }
        if (earliestFutureLead != null) {
            return earliestFutureLead
        }
        if (nowMs < dueAtMs) {
            val recentUnfiredLead = unfiredLeadTimes.lastOrNull { it <= nowMs && (nowMs - it) <= LEAD_RECENT_GRACE_MS }
            if (recentUnfiredLead != null) {
                return recentUnfiredLead
            }
        }
        return dueAtMs
    }

    /**
     * Aligns timer due timestamp to whole seconds (`spec/recurrence.md` §2.4).
     */
    fun computeTimerDueMs(startedAtMs: Long, timerMinutes: Int): Long {
        require(timerMinutes >= 1) { "timerMinutes must be >= 1, got $timerMinutes" }
        val alignedStart = startedAtMs - Math.floorMod(startedAtMs, 1_000L)
        return alignedStart + timerMinutes * 60_000L
    }

    /**
     * Helper to preview the next solar occurrence date for a lunar task in the UI.
     */
    fun previewNextLunarDate(
        lunarMonth: Int,
        lunarDay: Int,
        lunarIsLeap: Boolean,
        timeOfDayMinutes: Int,
        timezone: String,
        fromMs: Long,
    ): ZonedDateTime? {
        if (lunarMonth !in 1..12 || lunarDay !in 1..30) return null
        val previewTask = Task(
            id = "preview",
            title = "preview",
            triggerType = TriggerType.LUNAR,
            lunarMonth = lunarMonth,
            lunarDay = lunarDay,
            lunarIsLeap = lunarIsLeap,
            timeOfDayMinutes = timeOfDayMinutes,
            timezone = timezone,
        )
        val endMs = fromMs + 420L * 86_400_000L
        val first = expandLunar(previewTask, fromMs, endMs).firstOrNull() ?: return null
        return Instant.ofEpochMilli(first).atZone(safeZoneId(timezone))
    }

    private fun expandRrule(
        task: Task,
        windowStartMs: Long,
        windowEndMs: Long,
    ): List<Long> {
        val dueAtMs = task.dueAtMs ?: return emptyList()
        val rawRrule = task.rrule?.trim().orEmpty()
        if (rawRrule.isEmpty()) return emptyList()
        if (dueAtMs > windowEndMs) return emptyList()

        val cleanRule = if (rawRrule.startsWith("RRULE:", ignoreCase = true)) {
            rawRrule.substring(6).trim()
        } else {
            rawRrule
        }
        if (cleanRule.isEmpty()) return emptyList()

        val zoneId = safeZoneId(task.timezone)
        val timeZone = TimeZone.getTimeZone(zoneId)
        val startZdt = Instant.ofEpochMilli(dueAtMs).atZone(zoneId)

        // Note: org.dmfs.rfc5545.DateTime uses 0-based months (0 = January .. 11 = December).
        val startDt = DateTime(
            timeZone,
            startZdt.year,
            startZdt.monthValue - 1,
            startZdt.dayOfMonth,
            startZdt.hour,
            startZdt.minute,
            startZdt.second,
        )

        val rule = runCatching { RecurrenceRule(cleanRule) }.getOrNull() ?: return emptyList()
        val iterator = rule.iterator(startDt)

        // Fast-forward only for infinite rules (no COUNT) when DTSTART is far before the window.
        if (rule.count == null && dueAtMs < windowStartMs - 7L * 86_400_000L) {
            val fastForwardTarget = Instant.ofEpochMilli(windowStartMs - 86_400_000L).atZone(zoneId)
            val ffDt = DateTime(
                timeZone,
                fastForwardTarget.year,
                fastForwardTarget.monthValue - 1,
                fastForwardTarget.dayOfMonth,
                fastForwardTarget.hour,
                fastForwardTarget.minute,
                fastForwardTarget.second,
            )
            runCatching { iterator.fastForward(ffDt) }
        }

        val results = LinkedHashSet<Long>()
        var iterations = 0
        while (iterator.hasNext() && iterations < MAX_RRULE_ITERATIONS) {
            iterations += 1
            val next = iterator.nextDateTime()
            val epochMs = if (next.isAllDay) {
                ZonedDateTime.of(
                    next.year,
                    next.month + 1,
                    next.dayOfMonth,
                    startZdt.hour,
                    startZdt.minute,
                    startZdt.second,
                    0,
                    zoneId,
                ).toInstant().toEpochMilli()
            } else {
                ZonedDateTime.of(
                    next.year,
                    next.month + 1,
                    next.dayOfMonth,
                    next.hours,
                    next.minutes,
                    next.seconds,
                    0,
                    zoneId,
                ).toInstant().toEpochMilli()
            }
            if (epochMs > windowEndMs) break
            if (epochMs >= windowStartMs) {
                results.add(epochMs)
            }
        }
        return results.sorted()
    }

    private fun expandLunar(
        task: Task,
        windowStartMs: Long,
        windowEndMs: Long,
    ): List<Long> {
        val lunarMonth = task.lunarMonth ?: return emptyList()
        val lunarDay = task.lunarDay ?: return emptyList()
        if (lunarMonth !in 1..12 || lunarDay !in 1..30) return emptyList()

        val zoneId = safeZoneId(task.timezone)
        val wallMinutes = (task.timeOfDayMinutes ?: 540).coerceIn(0, 1439)
        val startYear = Instant.ofEpochMilli(windowStartMs).atZone(zoneId).year - 1
        val endYear = Instant.ofEpochMilli(windowEndMs).atZone(zoneId).year + 1

        val results = LinkedHashSet<Long>()
        for (lunarYear in startYear..endYear) {
            val leapMonth = runCatching { LunarYear.fromYear(lunarYear).leapMonth }.getOrNull() ?: continue
            val targetMonth = if (task.lunarIsLeap && leapMonth == lunarMonth) {
                -lunarMonth
            } else {
                lunarMonth
            }
            val dayCount = runCatching { LunarMonth.fromYm(lunarYear, targetMonth).dayCount }.getOrNull() ?: continue
            val actualDay = minOf(lunarDay, dayCount)
            val solar = runCatching { Lunar.fromYmd(lunarYear, targetMonth, actualDay).solar }.getOrNull() ?: continue
            val localDate = LocalDate.of(solar.year, solar.month, solar.day)
            val epochMs = combineLocalDateAndMinutes(localDate, wallMinutes, zoneId)
            if (epochMs in windowStartMs..windowEndMs) {
                results.add(epochMs)
            }
        }
        return results.sorted()
    }

    private fun expandWorkday(
        task: Task,
        windowStartMs: Long,
        windowEndMs: Long,
        holidays: HolidayCalendar,
    ): List<Long> {
        val zoneId = safeZoneId(task.timezone)
        val wallMinutes = (task.timeOfDayMinutes ?: 540).coerceIn(0, 1439)
        val startDate = Instant.ofEpochMilli(windowStartMs).atZone(zoneId).toLocalDate()
        val endDate = Instant.ofEpochMilli(windowEndMs).atZone(zoneId).toLocalDate()

        val results = ArrayList<Long>()
        var current = startDate
        while (!current.isAfter(endDate)) {
            if (holidays.isWorkday(current)) {
                val epochMs = combineLocalDateAndMinutes(current, wallMinutes, zoneId)
                if (epochMs in windowStartMs..windowEndMs) {
                    results.add(epochMs)
                }
            }
            current = current.plusDays(1)
        }
        return results
    }

    fun combineLocalDateAndMinutes(
        date: LocalDate,
        minutesOfDay: Int,
        zoneId: ZoneId,
    ): Long {
        val clamped = minutesOfDay.coerceIn(0, 1439)
        val time = LocalTime.of(clamped / 60, clamped % 60)
        return ZonedDateTime.of(date, time, zoneId).toInstant().toEpochMilli()
    }

    fun safeZoneId(timezone: String): ZoneId =
        runCatching { ZoneId.of(timezone) }.getOrElse { ZoneId.systemDefault() }
}
