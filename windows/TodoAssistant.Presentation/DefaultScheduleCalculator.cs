using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Presentation;

public sealed record SmartDefaultTimeResult(
    long DueAtMs,
    bool AvoidedNight,
    string? Annotation);

/// <summary>
/// I-06 / N-03 / N-21: Sensible default reminder time & quick-add preset calculations.
/// - Smart default: ceil(now + 1h, 15 min); if inside 22:00-07:00 or active QuietHours window,
///   rolls forward to next 09:00 and sets AvoidedNight = true ("已避开夜间").
/// - Presets: 1h, tonight, tomorrow, weekend (upcoming Sat 09:00), inbox.
/// </summary>
public static class DefaultScheduleCalculator
{
    public const string PresetOneHour = "1h";
    public const string PresetTonight = "tonight";
    public const string PresetTomorrow = "tomorrow";
    public const string PresetWeekend = "weekend";
    public const string PresetInbox = "inbox";

    public static SmartDefaultTimeResult ComputeSmartDefaultOnceDueMs(
        long nowMs,
        string timezone,
        QuietHoursPolicy? quietHours = null)
    {
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(timezone);
        DateTimeOffset localNow = TimeZoneHelper.UtcMsToZoned(nowMs, tz);
        DateTimeOffset candidate = CeilToQuarterHour(localNow.AddHours(1));

        bool inNight = IsNightOrQuiet(candidate, timezone, quietHours);
        if (!inNight)
        {
            return new SmartDefaultTimeResult(candidate.ToUnixTimeMilliseconds(), false, null);
        }

        // Roll forward to next 09:00 local time.
        DateOnly candDate = DateOnly.FromDateTime(candidate.DateTime);
        DateOnly targetDate = candidate.TimeOfDay < new TimeSpan(9, 0, 0)
            ? candDate
            : candDate.AddDays(1);
        long rolledMs = TimeZoneHelper.LocalDateTimeToUtcMs(targetDate, 9 * 60, tz);

        // If quiet hours end later than 09:00, snap to quiet hours end.
        if (quietHours is { Enabled: true } && QuietHoursEngine.IsInQuietHours(rolledMs, timezone, quietHours))
        {
            rolledMs = QuietHoursEngine.ComputeQuietHoursEndMs(rolledMs, timezone, quietHours);
        }

        return new SmartDefaultTimeResult(rolledMs, true, "已避开夜间");
    }

    public static (TriggerType Trigger, long? DueAtMs, string Label) ComputeQuickAddPreset(
        string presetKey,
        long nowMs,
        string timezone,
        QuietHoursPolicy? quietHours = null)
    {
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(timezone);
        string normalized = (presetKey?.Trim().ToLowerInvariant()) switch
        {
            PresetTonight => PresetTonight,
            PresetTomorrow => PresetTomorrow,
            PresetWeekend => PresetWeekend,
            PresetInbox => PresetInbox,
            _ => PresetOneHour
        };

        switch (normalized)
        {
            case PresetOneHour:
            {
                SmartDefaultTimeResult res = ComputeSmartDefaultOnceDueMs(nowMs, timezone, quietHours);
                string label = res.AvoidedNight ? "明早 09:00" : "1 小时后";
                return (TriggerType.Once, res.DueAtMs, label);
            }
            case PresetTonight:
            {
                long dueMs = ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, timezone);
                string label = ReminderStateMachine.GetSnoozeTonightLabel(nowMs, timezone);
                return (TriggerType.Once, dueMs, label);
            }
            case PresetTomorrow:
            {
                long dueMs = ReminderStateMachine.ComputeSnoozeTomorrowMorningMs(nowMs, timezone);
                string label = ReminderStateMachine.GetTomorrowMorningLabel(nowMs, timezone);
                return (TriggerType.Once, dueMs, label);
            }
            case PresetWeekend:
            {
                long dueMs = ComputeUpcomingWeekendMorningMs(nowMs, tz);
                return (TriggerType.Once, dueMs, "周末 09:00");
            }
            default:
                return (TriggerType.Inbox, null, "收件箱");
        }
    }

    public static long ComputeUpcomingWeekendMorningMs(long nowMs, TimeZoneInfo tz)
    {
        DateTimeOffset localNow = TimeZoneHelper.UtcMsToZoned(nowMs, tz);
        DateOnly today = DateOnly.FromDateTime(localNow.DateTime);

        int daysUntilSaturday = ((int)DayOfWeek.Saturday - (int)localNow.DayOfWeek + 7) % 7;
        if (daysUntilSaturday == 0 && localNow.TimeOfDay >= new TimeSpan(9, 0, 0))
        {
            // Already Saturday >= 09:00 -> pick Sunday 09:00.
            return TimeZoneHelper.LocalDateTimeToUtcMs(today.AddDays(1), 9 * 60, tz);
        }

        if (localNow.DayOfWeek == DayOfWeek.Sunday && localNow.TimeOfDay < new TimeSpan(9, 0, 0))
        {
            return TimeZoneHelper.LocalDateTimeToUtcMs(today, 9 * 60, tz);
        }

        if (daysUntilSaturday == 0)
        {
            return TimeZoneHelper.LocalDateTimeToUtcMs(today, 9 * 60, tz);
        }

        return TimeZoneHelper.LocalDateTimeToUtcMs(today.AddDays(daysUntilSaturday), 9 * 60, tz);
    }

    public static bool IsOneHourPresetNightRolled(long nowMs, string timezone, QuietHoursPolicy? quietHours = null) =>
        ComputeSmartDefaultOnceDueMs(nowMs, timezone, quietHours).AvoidedNight;

    private static DateTimeOffset CeilToQuarterHour(DateTimeOffset dt)
    {
        int totalMinutes = dt.Hour * 60 + dt.Minute;
        bool hasSubMinute = dt.Second > 0 || dt.Millisecond > 0;
        int remainder = totalMinutes % 15;
        int addMin = remainder == 0 && !hasSubMinute ? 0 : 15 - remainder;
        var baseDt = new DateTimeOffset(dt.Year, dt.Month, dt.Day, dt.Hour, dt.Minute, 0, dt.Offset);
        return baseDt.AddMinutes(addMin);
    }

    private static bool IsNightOrQuiet(DateTimeOffset candidate, string timezone, QuietHoursPolicy? quietHours)
    {
        int minutes = candidate.Hour * 60 + candidate.Minute;
        // Standard night window: 22:00..06:59
        if (minutes >= 22 * 60 || minutes < 7 * 60)
        {
            return true;
        }

        if (quietHours is { Enabled: true })
        {
            return QuietHoursEngine.IsInQuietHours(candidate.ToUnixTimeMilliseconds(), timezone, quietHours);
        }

        return false;
    }
}
