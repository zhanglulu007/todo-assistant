using Ical.Net.CalendarComponents;
using Ical.Net.DataTypes;
using Lunar;
using TodoAssistant.Core.Models;

namespace TodoAssistant.Core.Recurrence;

/// <summary>
/// Deterministic recurrence expansion engine covering all 8 TodoAssistant trigger types
/// per spec/recurrence.md (once, rrule, interval, timer, deadline, lunar, workday, inbox).
/// </summary>
public static class RecurrenceEngine
{
    private const long MinuteMs = 60_000L;
    private const int DefaultTimeOfDayMinutes = 540; // 09:00

    public static string MakeOccurrenceId(string taskId, TriggerType triggerType, long? scheduledAtMs)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(taskId);

        if (triggerType == TriggerType.Inbox)
        {
            return $"{taskId}@inbox";
        }

        if (!scheduledAtMs.HasValue)
        {
            throw new ArgumentException(
                $"scheduledAtMs is required for trigger type '{triggerType.ToWireString()}'.",
                nameof(scheduledAtMs));
        }

        return $"{taskId}@{scheduledAtMs.Value}";
    }

    public static IReadOnlyList<long> Expand(
        TaskItem task,
        long windowStartMs,
        long windowEndMs,
        HolidayCalendar? holidays = null)
    {
        ArgumentNullException.ThrowIfNull(task);

        if (windowEndMs < windowStartMs)
        {
            return [];
        }

        return task.TriggerType switch
        {
            TriggerType.Once => ExpandSingleDue(task.DueAtMs, windowStartMs, windowEndMs),
            TriggerType.Deadline => ExpandSingleDue(task.DueAtMs, windowStartMs, windowEndMs),
            TriggerType.RRule => ExpandRRule(task, windowStartMs, windowEndMs),
            TriggerType.Lunar => ExpandLunar(task, windowStartMs, windowEndMs),
            TriggerType.Workday => ExpandWorkday(task, windowStartMs, windowEndMs, holidays ?? HolidayCalendar.Default),
            TriggerType.Timer => [],
            TriggerType.Interval => [],
            TriggerType.Inbox => [],
            _ => []
        };
    }

    public static long ComputeNextIntervalMs(
        int intervalDays,
        int timeOfDayMinutes,
        string timezone,
        long completedAtMs)
    {
        int days = Math.Max(1, intervalDays);
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(timezone);
        DateTimeOffset completedLocal = TimeZoneHelper.UtcMsToZoned(completedAtMs, tz);
        DateOnly nextDate = DateOnly.FromDateTime(completedLocal.DateTime).AddDays(days);
        return TimeZoneHelper.LocalDateTimeToUtcMs(nextDate, timeOfDayMinutes, tz);
    }

    public static long ComputeNextIntervalMs(TaskItem task, long completedAtMs)
    {
        ArgumentNullException.ThrowIfNull(task);

        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(task.Timezone);
        int timeOfDayMinutes;
        if (task.TimeOfDayMinutes.HasValue)
        {
            timeOfDayMinutes = task.TimeOfDayMinutes.Value;
        }
        else if (task.DueAtMs.HasValue)
        {
            DateTimeOffset dueLocal = TimeZoneHelper.UtcMsToZoned(task.DueAtMs.Value, tz);
            timeOfDayMinutes = dueLocal.Hour * 60 + dueLocal.Minute;
        }
        else
        {
            timeOfDayMinutes = DefaultTimeOfDayMinutes;
        }

        return ComputeNextIntervalMs(task.IntervalDays ?? 1, timeOfDayMinutes, task.Timezone, completedAtMs);
    }

    public static IReadOnlyList<long> ComputeDeadlineFireTimes(
        long dueAtMs,
        IReadOnlyList<int> leadRemindersMinutes)
    {
        ArgumentNullException.ThrowIfNull(leadRemindersMinutes);

        var result = new List<long>();
        foreach (int leadMinutes in leadRemindersMinutes.Where(m => m > 0).Distinct().OrderDescending())
        {
            result.Add(dueAtMs - leadMinutes * MinuteMs);
        }

        result.Add(dueAtMs);
        return result;
    }

    /// <summary>
    /// Standardizes timer due timestamps to whole seconds per spec/recurrence.md §2.4:
    /// startedAtMs - (startedAtMs % 1000) + timerMinutes * 60_000L.
    /// </summary>
    public static long ComputeTimerDueMs(long startedAtMs, int timerMinutes)
    {
        int minutes = Math.Max(1, timerMinutes);
        long rem = startedAtMs % 1000L;
        if (rem < 0)
        {
            rem += 1000L;
        }

        long alignedStartMs = startedAtMs - rem;
        return alignedStartMs + minutes * MinuteMs;
    }

    /// <summary>
    /// Validates an RFC 5545 RRULE string (with or without leading "RRULE:" prefix).
    /// </summary>
    public static bool TryValidateRRule(string? rrule, out string? errorMessage)
    {
        if (string.IsNullOrWhiteSpace(rrule))
        {
            errorMessage = "请输入重复规则。";
            return false;
        }

        string ruleText = rrule.Trim();
        if (ruleText.StartsWith("RRULE:", StringComparison.OrdinalIgnoreCase))
        {
            ruleText = ruleText["RRULE:".Length..].Trim();
        }

        if (string.IsNullOrEmpty(ruleText) ||
            !ruleText.Contains("FREQ=", StringComparison.OrdinalIgnoreCase))
        {
            errorMessage = "重复规则缺少有效的频率（FREQ）。";
            return false;
        }

        try
        {
            _ = new RecurrencePattern(ruleText);
            errorMessage = null;
            return true;
        }
        catch (Exception ex)
        {
            errorMessage = $"重复规则格式无效：{ex.Message}";
            return false;
        }
    }

    private static IReadOnlyList<long> ExpandSingleDue(long? dueAtMs, long windowStartMs, long windowEndMs)
    {
        if (dueAtMs.HasValue && dueAtMs.Value >= windowStartMs && dueAtMs.Value <= windowEndMs)
        {
            return [dueAtMs.Value];
        }

        return [];
    }

    private static IReadOnlyList<long> ExpandRRule(TaskItem task, long windowStartMs, long windowEndMs)
    {
        if (!task.DueAtMs.HasValue || string.IsNullOrWhiteSpace(task.RRule))
        {
            return [];
        }

        string ruleText = task.RRule.Trim();
        if (ruleText.StartsWith("RRULE:", StringComparison.OrdinalIgnoreCase))
        {
            ruleText = ruleText["RRULE:".Length..].Trim();
        }

        if (string.IsNullOrEmpty(ruleText))
        {
            return [];
        }

        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(task.Timezone);
        string ianaTzId = ResolveIanaId(task.Timezone, tz);

        DateTimeOffset dtStartLocal = TimeZoneHelper.UtcMsToZoned(task.DueAtMs.Value, tz);
        var dtStart = new CalDateTime(
            dtStartLocal.Year,
            dtStartLocal.Month,
            dtStartLocal.Day,
            dtStartLocal.Hour,
            dtStartLocal.Minute,
            dtStartLocal.Second,
            ianaTzId);

        RecurrencePattern pattern;
        try
        {
            pattern = new RecurrencePattern(ruleText);
        }
        catch (Exception)
        {
            return [];
        }

        var calEvent = new CalendarEvent
        {
            DtStart = dtStart,
            RecurrenceRule = pattern
        };

        // Evaluate from dtStart (not periodStart) so COUNT and INTERVAL anchors always honor DTSTART accurately.
        var results = new SortedSet<long>();
        int safetyGuard = 0;
        const int MaxEvaluatedInstances = 50_000;

        foreach (Ical.Net.DataTypes.Occurrence occ in calEvent.GetOccurrences(dtStart))
        {
            if (++safetyGuard > MaxEvaluatedInstances)
            {
                break;
            }

            CalDateTime startTime = occ.Period.StartTime;
            long ms = CalDateTimeToUtcMs(startTime, tz);

            if (ms > windowEndMs)
            {
                break;
            }

            if (ms >= windowStartMs)
            {
                results.Add(ms);
            }
        }

        return results.ToArray();
    }

    private static IReadOnlyList<long> ExpandLunar(TaskItem task, long windowStartMs, long windowEndMs)
    {
        if (!task.LunarMonth.HasValue || !task.LunarDay.HasValue)
        {
            return [];
        }

        int lunarMonth = Math.Clamp(task.LunarMonth.Value, 1, 12);
        int lunarDay = Math.Clamp(task.LunarDay.Value, 1, 30);
        int timeOfDay = task.TimeOfDayMinutes ?? DefaultTimeOfDayMinutes;
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(task.Timezone);

        int startSolarYear = TimeZoneHelper.UtcMsToZoned(windowStartMs, tz).Year;
        int endSolarYear = TimeZoneHelper.UtcMsToZoned(windowEndMs, tz).Year;

        var results = new SortedSet<long>();

        for (int lunarYear = startSolarYear - 1; lunarYear <= endSolarYear + 1; lunarYear++)
        {
            LunarYear ly = LunarYear.FromYear(lunarYear);
            int targetMonth = task.LunarIsLeap && ly.LeapMonth == lunarMonth
                ? -lunarMonth
                : lunarMonth;

            LunarMonth? lm = LunarMonth.FromYm(lunarYear, targetMonth);
            if (lm is null)
            {
                continue;
            }

            int actualDay = Math.Min(lunarDay, lm.DayCount);
            Lunar.Lunar lunar = Lunar.Lunar.FromYmdHms(lunarYear, targetMonth, actualDay, 0, 0, 0);
            Solar solar = lunar.Solar;
            var solarDate = new DateOnly(solar.Year, solar.Month, solar.Day);

            long utcMs = TimeZoneHelper.LocalDateTimeToUtcMs(solarDate, timeOfDay, tz);
            if (utcMs >= windowStartMs && utcMs <= windowEndMs)
            {
                results.Add(utcMs);
            }
        }

        return results.ToArray();
    }

    private static IReadOnlyList<long> ExpandWorkday(
        TaskItem task,
        long windowStartMs,
        long windowEndMs,
        HolidayCalendar holidays)
    {
        int timeOfDay = task.TimeOfDayMinutes ?? DefaultTimeOfDayMinutes;
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(task.Timezone);

        DateOnly startDate = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(windowStartMs, tz).DateTime);
        DateOnly endDate = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(windowEndMs, tz).DateTime);

        var results = new List<long>();
        for (DateOnly d = startDate; d <= endDate; d = d.AddDays(1))
        {
            if (!holidays.IsWorkday(d))
            {
                continue;
            }

            long utcMs = TimeZoneHelper.LocalDateTimeToUtcMs(d, timeOfDay, tz);
            if (utcMs >= windowStartMs && utcMs <= windowEndMs)
            {
                results.Add(utcMs);
            }
        }

        return results;
    }

    private static string ResolveIanaId(string? requestedTz, TimeZoneInfo resolvedTz)
    {
        if (!string.IsNullOrWhiteSpace(requestedTz) && requestedTz.Contains('/'))
        {
            return requestedTz.Trim();
        }

        if (resolvedTz.HasIanaId)
        {
            return resolvedTz.Id;
        }

        if (TimeZoneInfo.TryConvertWindowsIdToIanaId(resolvedTz.Id, out string? ianaId) &&
            !string.IsNullOrWhiteSpace(ianaId))
        {
            return ianaId;
        }

        return TimeZoneHelper.FallbackIanaId;
    }

    private static long CalDateTimeToUtcMs(CalDateTime dt, TimeZoneInfo fallbackTz)
    {
        if (dt.IsUtc)
        {
            DateTime utc = DateTime.SpecifyKind(dt.AsUtc, DateTimeKind.Utc);
            return new DateTimeOffset(utc).ToUnixTimeMilliseconds();
        }

        // E-02c: Resolve wall-clock local time through TimeZoneHelper so DST spring-forward
        // gaps and fall-back overlaps match java.time.ZonedDateTime on Android bit-for-bit.
        return TimeZoneHelper.LocalDateTimeToUtcMs(dt.Value, fallbackTz);
    }
}
