using System.Globalization;
using System.Text.Json.Serialization;
using TodoAssistant.Core.Models;

namespace TodoAssistant.Core.Recurrence;

public sealed record QuietHoursWindow(
    [property: JsonPropertyName("startMinutes")] int StartMinutes,
    [property: JsonPropertyName("endMinutes")] int EndMinutes)
{
    [JsonIgnore]
    public bool IsValid => Math.Clamp(StartMinutes, 0, 1439) != Math.Clamp(EndMinutes, 0, 1439);
}

public sealed record QuietHoursPolicy(
    [property: JsonPropertyName("enabled")] bool Enabled = false,
    [property: JsonPropertyName("startMinutes")] int StartMinutes = 1380,
    [property: JsonPropertyName("endMinutes")] int EndMinutes = 420,
    [property: JsonPropertyName("allowAlarmBypass")] bool AllowAlarmBypass = true,
    [property: JsonPropertyName("extraWindows")] IReadOnlyList<QuietHoursWindow>? ExtraWindows = null)
{
    public bool Equals(QuietHoursPolicy? other)
    {
        if (other is null) return false;
        if (ReferenceEquals(this, other)) return true;
        if (Enabled != other.Enabled ||
            StartMinutes != other.StartMinutes ||
            EndMinutes != other.EndMinutes ||
            AllowAlarmBypass != other.AllowAlarmBypass)
        {
            return false;
        }

        int countA = ExtraWindows?.Count ?? 0;
        int countB = other.ExtraWindows?.Count ?? 0;
        if (countA != countB) return false;
        for (int i = 0; i < countA; i++)
        {
            if (ExtraWindows![i] != other.ExtraWindows![i]) return false;
        }

        return true;
    }

    public override int GetHashCode()
    {
        var hc = new HashCode();
        hc.Add(Enabled);
        hc.Add(StartMinutes);
        hc.Add(EndMinutes);
        hc.Add(AllowAlarmBypass);
        if (ExtraWindows is { Count: > 0 })
        {
            foreach (QuietHoursWindow w in ExtraWindows)
            {
                hc.Add(w);
            }
        }

        return hc.ToHashCode();
    }

    public IReadOnlyList<QuietHoursWindow> AllWindows()
    {
        var list = new List<QuietHoursWindow>(1 + (ExtraWindows?.Count ?? 0))
        {
            new(Math.Clamp(StartMinutes, 0, 1439), Math.Clamp(EndMinutes, 0, 1439))
        };

        if (ExtraWindows is { Count: > 0 })
        {
            foreach (QuietHoursWindow w in ExtraWindows)
            {
                list.Add(new QuietHoursWindow(Math.Clamp(w.StartMinutes, 0, 1439), Math.Clamp(w.EndMinutes, 0, 1439)));
            }
        }

        return list;
    }
}

public sealed record MissedSummaryPolicy(
    [property: JsonPropertyName("enabled")] bool Enabled = true,
    [property: JsonPropertyName("summaryTimeMinutes")] int SummaryTimeMinutes = 510);

/// <summary>
/// Pure deterministic Quiet Hours (DND) and Daily Missed Summary Digest policy evaluator
/// implementing spec/recurrence.md §5 verbatim plus F-30 extra quiet-hours windows (aligned with Android).
/// </summary>
public static class QuietHoursEngine
{
    private static bool IsMinuteInWindow(int minuteOfDay, QuietHoursWindow window)
    {
        int start = Math.Clamp(window.StartMinutes, 0, 1439);
        int end = Math.Clamp(window.EndMinutes, 0, 1439);
        if (start == end)
        {
            return false;
        }

        return start < end
            ? minuteOfDay >= start && minuteOfDay < end
            : minuteOfDay >= start || minuteOfDay < end;
    }

    private static long? ComputeWindowEndMs(long nowMs, TimeZoneInfo tz, QuietHoursWindow window)
    {
        int start = Math.Clamp(window.StartMinutes, 0, 1439);
        int end = Math.Clamp(window.EndMinutes, 0, 1439);
        if (start == end)
        {
            return null;
        }

        DateTimeOffset zoned = TimeZoneHelper.UtcMsToZoned(nowMs, tz);
        int minuteOfDay = zoned.Hour * 60 + zoned.Minute;
        if (!IsMinuteInWindow(minuteOfDay, window))
        {
            return null;
        }

        DateOnly localDate = DateOnly.FromDateTime(zoned.DateTime);
        DateOnly targetDate = start < end
            ? localDate
            : (minuteOfDay >= start ? localDate.AddDays(1) : localDate);
        return TimeZoneHelper.LocalDateTimeToUtcMs(targetDate, end, tz);
    }

    public static bool IsInQuietHours(long nowMs, string timezone, QuietHoursPolicy policy)
    {
        ArgumentNullException.ThrowIfNull(policy);

        if (!policy.Enabled)
        {
            return false;
        }

        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(timezone);
        DateTimeOffset zoned = TimeZoneHelper.UtcMsToZoned(nowMs, tz);
        int minuteOfDay = zoned.Hour * 60 + zoned.Minute;

        foreach (QuietHoursWindow window in policy.AllWindows())
        {
            if (IsMinuteInWindow(minuteOfDay, window))
            {
                return true;
            }
        }

        return false;
    }

    public static bool ShouldSuppressNotification(
        long nowMs,
        string timezone,
        AckMode ackMode,
        bool isLeadReminder,
        QuietHoursPolicy policy)
    {
        if (!IsInQuietHours(nowMs, timezone, policy))
        {
            return false;
        }

        if (ackMode == AckMode.Alarm && !isLeadReminder && policy.AllowAlarmBypass)
        {
            return false;
        }

        return true;
    }

    public static long ComputeQuietHoursEndMs(long nowMs, string timezone, QuietHoursPolicy policy)
    {
        ArgumentNullException.ThrowIfNull(policy);

        if (!policy.Enabled)
        {
            return nowMs;
        }

        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(timezone);
        IReadOnlyList<QuietHoursWindow> windows = policy.AllWindows();
        long cursorMs = nowMs;

        // Follow overlapping/chained windows up to windows.Count + 1 hops to guarantee termination (mirrors Android).
        for (int hop = 0; hop <= windows.Count; hop++)
        {
            long? maxEnd = null;
            foreach (QuietHoursWindow window in windows)
            {
                long? endMs = ComputeWindowEndMs(cursorMs, tz, window);
                if (endMs.HasValue && (!maxEnd.HasValue || endMs.Value > maxEnd.Value))
                {
                    maxEnd = endMs.Value;
                }
            }

            if (!maxEnd.HasValue || maxEnd.Value <= cursorMs)
            {
                return cursorMs;
            }

            cursorMs = maxEnd.Value;
        }

        return cursorMs;
    }

    public static long? ComputeDeferredNextFireMs(
        long firedAtMs,
        long? normalNextFireMs,
        string timezone,
        AckMode ackMode,
        bool isLeadReminder,
        QuietHoursPolicy policy)
    {
        if (!normalNextFireMs.HasValue)
        {
            return null;
        }

        if (!ShouldSuppressNotification(firedAtMs, timezone, ackMode, isLeadReminder, policy))
        {
            return normalNextFireMs;
        }

        long quietEndMs = ComputeQuietHoursEndMs(firedAtMs, timezone, policy);
        return Math.Max(normalNextFireMs.Value, quietEndMs);
    }

    public static string FormatLocalDateIso(long nowMs, string timezone)
    {
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(timezone);
        DateOnly localDate = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(nowMs, tz).DateTime);
        return localDate.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
    }

    public static bool IsDigestDueNow(
        long nowMs,
        string timezone,
        int summaryTimeMinutes,
        string? lastDigestDateIso)
    {
        int clampedSummary = Math.Clamp(summaryTimeMinutes, 0, 1439);
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(timezone);
        DateOnly localDate = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(nowMs, tz).DateTime);
        string todayIso = localDate.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
        long todayTargetMs = TimeZoneHelper.LocalDateTimeToUtcMs(localDate, clampedSummary, tz);

        return !string.Equals(lastDigestDateIso, todayIso, StringComparison.Ordinal)
            && nowMs >= todayTargetMs;
    }

    public static long ComputeNextDigestFireMs(
        long nowMs,
        string timezone,
        int summaryTimeMinutes,
        string? lastDigestDateIso)
    {
        int clampedSummary = Math.Clamp(summaryTimeMinutes, 0, 1439);
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(timezone);
        DateOnly localDate = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(nowMs, tz).DateTime);
        string todayIso = localDate.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
        long todayTargetMs = TimeZoneHelper.LocalDateTimeToUtcMs(localDate, clampedSummary, tz);

        if (!string.Equals(lastDigestDateIso, todayIso, StringComparison.Ordinal) && nowMs < todayTargetMs)
        {
            return todayTargetMs;
        }

        return TimeZoneHelper.LocalDateTimeToUtcMs(localDate.AddDays(1), clampedSummary, tz);
    }
}
