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

    public static long LocalDateTimeToUtcMs(DateTime unspecifiedLocal, TimeZoneInfo tz)
    {
        DateTime local = DateTime.SpecifyKind(unspecifiedLocal, DateTimeKind.Unspecified);

        // If wall-clock time falls in a DST spring-forward gap, advance past the gap.
        while (tz.IsInvalidTime(local))
        {
            local = local.AddMinutes(30);
        }

        TimeSpan offset = tz.GetUtcOffset(local);
        return new DateTimeOffset(local, offset).ToUnixTimeMilliseconds();
    }

    public static (long StartMs, long EndMs) GetLocalDayBoundsMs(DateOnly localDate, TimeZoneInfo tz)
    {
        long startMs = LocalDateTimeToUtcMs(localDate.ToDateTime(TimeOnly.MinValue, DateTimeKind.Unspecified), tz);
        long nextStartMs = LocalDateTimeToUtcMs(localDate.AddDays(1).ToDateTime(TimeOnly.MinValue, DateTimeKind.Unspecified), tz);
        return (startMs, nextStartMs - 1);
    }
}
