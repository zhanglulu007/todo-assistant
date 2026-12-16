namespace TodoAssistant.Core.Recurrence;

public static class TimeZoneHelper
{
    public const string FallbackIanaId = "Asia/Shanghai";

    public static string GetDefaultIanaTimeZoneId()
    {
        TimeZoneInfo local = TimeZoneInfo.Local;
        if (local.HasIanaId)
        {
            return local.Id;
        }

        if (TimeZoneInfo.TryConvertWindowsIdToIanaId(local.Id, out string? ianaId) &&
            !string.IsNullOrWhiteSpace(ianaId))
        {
            return ianaId;
        }

        return FallbackIanaId;
    }

    public static TimeZoneInfo ResolveTimeZone(string? timezoneId)
    {
        if (string.IsNullOrWhiteSpace(timezoneId))
        {
            return TimeZoneInfo.Local;
        }

        string trimmed = timezoneId.Trim();
        try
        {
            return TimeZoneInfo.FindSystemTimeZoneById(trimmed);
        }
        catch (TimeZoneNotFoundException)
        {
            if (TimeZoneInfo.TryConvertIanaIdToWindowsId(trimmed, out string? windowsId))
            {
                return TimeZoneInfo.FindSystemTimeZoneById(windowsId);
            }

            return TimeZoneInfo.Local;
        }
    }

    public static DateTimeOffset UtcMsToZoned(long utcMs, TimeZoneInfo tz)
    {
        DateTimeOffset utc = DateTimeOffset.FromUnixTimeMilliseconds(utcMs);
        return TimeZoneInfo.ConvertTime(utc, tz);
    }

    public static long LocalDateTimeToUtcMs(DateOnly date, int timeOfDayMinutes, TimeZoneInfo tz)
    {
        int clamped = Math.Clamp(timeOfDayMinutes, 0, 1439);
        int hour = clamped / 60;
        int minute = clamped % 60;
        return LocalDateTimeToUtcMs(date.ToDateTime(new TimeOnly(hour, minute), DateTimeKind.Unspecified), tz);
    }

    /// <summary>
    /// Converts an unspecified wall-clock local <see cref="DateTime"/> to UTC epoch milliseconds using
    /// JSR-310 / <c>java.time.ZonedDateTime.of(LocalDateTime, ZoneId)</c> DST semantics (E-02c):
    /// <list type="bullet">
    ///   <item>Spring-forward gap (<c>IsInvalidTime</c>): shifts forward by the full transition gap duration (e.g. 02:30 → 03:30).</item>
    ///   <item>Fall-back overlap (<c>IsAmbiguousTime</c>): selects the earlier UTC instant (larger UTC offset, e.g. EDT -04:00 over EST -05:00).</item>
    /// </list>
    /// </summary>
    public static long LocalDateTimeToUtcMs(DateTime unspecifiedLocal, TimeZoneInfo tz)
    {
        DateTime local = DateTime.SpecifyKind(unspecifiedLocal, DateTimeKind.Unspecified);

        if (tz.IsInvalidTime(local))
        {
            DateTime probeBefore = local.AddHours(-2);
            while (tz.IsInvalidTime(probeBefore))
            {
                probeBefore = probeBefore.AddHours(-1);
            }

            DateTime probeAfter = local.AddHours(2);
            while (tz.IsInvalidTime(probeAfter))
            {
                probeAfter = probeAfter.AddHours(1);
            }

            TimeSpan offsetBefore = tz.GetUtcOffset(probeBefore);
            TimeSpan offsetAfter = tz.GetUtcOffset(probeAfter);
            TimeSpan gap = offsetAfter - offsetBefore;

            if (gap > TimeSpan.Zero)
            {
                local = local.Add(gap);
            }

            while (tz.IsInvalidTime(local))
            {
                local = local.AddMinutes(1);
            }
        }

        TimeSpan offset;
        if (tz.IsAmbiguousTime(local))
        {
            TimeSpan[] offsets = tz.GetAmbiguousTimeOffsets(local);
            // Larger UTC offset produces the earlier UTC instant (local - offset), matching java.time.
            offset = offsets.Length > 0 ? offsets.Max() : tz.GetUtcOffset(local);
        }
        else
        {
            offset = tz.GetUtcOffset(local);
        }

        return new DateTimeOffset(local, offset).ToUnixTimeMilliseconds();
    }

    public static (long StartMs, long EndMs) GetLocalDayBoundsMs(DateOnly localDate, TimeZoneInfo tz)
    {
        long startMs = LocalDateTimeToUtcMs(localDate.ToDateTime(TimeOnly.MinValue, DateTimeKind.Unspecified), tz);
        long nextStartMs = LocalDateTimeToUtcMs(localDate.AddDays(1).ToDateTime(TimeOnly.MinValue, DateTimeKind.Unspecified), tz);
        return (startMs, nextStartMs - 1);
    }
}
