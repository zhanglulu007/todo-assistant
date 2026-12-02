using System.Globalization;
using System.Text.Json.Serialization;
using TodoAssistant.Core.Models;

namespace TodoAssistant.Core.Recurrence;

public sealed record QuietHoursPolicy(
    [property: JsonPropertyName("enabled")] bool Enabled = false,
    [property: JsonPropertyName("startMinutes")] int StartMinutes = 1380,
    [property: JsonPropertyName("endMinutes")] int EndMinutes = 420,
    [property: JsonPropertyName("allowAlarmBypass")] bool AllowAlarmBypass = true);

public sealed record MissedSummaryPolicy(
    [property: JsonPropertyName("enabled")] bool Enabled = true,
    [property: JsonPropertyName("summaryTimeMinutes")] int SummaryTimeMinutes = 510);

/// <summary>
/// Pure deterministic Quiet Hours (DND) and Daily Missed Summary Digest policy evaluator
/// implementing spec/recurrence.md §5 verbatim.
/// </summary>
public static class QuietHoursEngine
{
    public static bool IsInQuietHours(long nowMs, string timezone, QuietHoursPolicy policy)
    {
        ArgumentNullException.ThrowIfNull(policy);

        int startMinutes = Math.Clamp(policy.StartMinutes, 0, 1439);
        int endMinutes = Math.Clamp(policy.EndMinutes, 0, 1439);
        if (!policy.Enabled || startMinutes == endMinutes)
        {
            return false;
        }

        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(timezone);
        DateTimeOffset zoned = TimeZoneHelper.UtcMsToZoned(nowMs, tz);
        int minuteOfDay = zoned.Hour * 60 + zoned.Minute;

        return startMinutes < endMinutes
            ? minuteOfDay >= startMinutes && minuteOfDay < endMinutes
            : minuteOfDay >= startMinutes || minuteOfDay < endMinutes;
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
        if (!IsInQuietHours(nowMs, timezone, policy))
        {
            return nowMs;
        }

        int startMinutes = Math.Clamp(policy.StartMinutes, 0, 1439);
        int endMinutes = Math.Clamp(policy.EndMinutes, 0, 1439);

        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(timezone);
        DateTimeOffset zoned = TimeZoneHelper.UtcMsToZoned(nowMs, tz);
        DateOnly localDate = DateOnly.FromDateTime(zoned.DateTime);
        int minuteOfDay = zoned.Hour * 60 + zoned.Minute;

        if (startMinutes < endMinutes)
        {
            return TimeZoneHelper.LocalDateTimeToUtcMs(localDate, endMinutes, tz);
        }

        return minuteOfDay >= startMinutes
            ? TimeZoneHelper.LocalDateTimeToUtcMs(localDate.AddDays(1), endMinutes, tz)
            : TimeZoneHelper.LocalDateTimeToUtcMs(localDate, endMinutes, tz);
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
