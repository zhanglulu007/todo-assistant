using System.Globalization;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Presentation;

/// <summary>
/// I-12 / N-50 / N-52: Single unified time formatter using CultureInfo.InvariantCulture across the entire Windows app.
/// Replaces all 7 ad-hoc date/time formats.
/// </summary>
public static class RelativeTimeFormatter
{
    private static readonly string[] WeekdayShort = ["周日", "周一", "周二", "周三", "周四", "周五", "周六"];

    /// <summary>
    /// Formats a timestamp relative to <paramref name="nowLocal"/>:
    /// 今天 18:00 / 明天 09:00 / 昨天 18:00 / 周五 09:00 (within +2..+6 days) / 12月28日 09:00 / 2027年1月3日 09:00.
    /// </summary>
    public static string FormatRelativeDateTime(long utcMs, DateTimeOffset? nowLocal = null, TimeZoneInfo? targetTz = null)
    {
        TimeZoneInfo tz = targetTz ?? TimeZoneInfo.Local;
        DateTimeOffset now = nowLocal ?? TimeZoneInfo.ConvertTime(DateTimeOffset.UtcNow, tz);
        DateTimeOffset target = TimeZoneHelper.UtcMsToZoned(utcMs, tz);

        DateOnly today = DateOnly.FromDateTime(now.DateTime);
        DateOnly targetDate = DateOnly.FromDateTime(target.DateTime);
        string timePart = target.ToString("HH:mm", CultureInfo.InvariantCulture);

        int dayDiff = targetDate.DayNumber - today.DayNumber;
        if (dayDiff == 0)
        {
            return $"今天 {timePart}";
        }

        if (dayDiff == 1)
        {
            return $"明天 {timePart}";
        }

        if (dayDiff == -1)
        {
            return $"昨天 {timePart}";
        }

        if (dayDiff is >= 2 and <= 6)
        {
            return $"{WeekdayShort[(int)target.DayOfWeek]} {timePart}";
        }

        if (target.Year != now.Year)
        {
            return $"{target.Year.ToString(CultureInfo.InvariantCulture)}年{target.Month.ToString(CultureInfo.InvariantCulture)}月{target.Day.ToString(CultureInfo.InvariantCulture)}日 {timePart}";
        }

        return $"{target.Month.ToString(CultureInfo.InvariantCulture)}月{target.Day.ToString(CultureInfo.InvariantCulture)}日 {timePart}";
    }

    /// <summary>
    /// Formats a local date heading (e.g., "今天 · 周三", "明天 · 周四", "周五 12月18日", "2027年1月3日 周日").
    /// </summary>
    public static string FormatRelativeDate(DateOnly targetDate, DateOnly? todayDate = null)
    {
        DateOnly today = todayDate ?? DateOnly.FromDateTime(DateTimeOffset.Now.DateTime);
        string wd = WeekdayShort[(int)targetDate.DayOfWeek];
        int dayDiff = targetDate.DayNumber - today.DayNumber;

        if (dayDiff == 0) return $"今天 · {wd}";
        if (dayDiff == 1) return $"明天 · {wd}";
        if (dayDiff == -1) return $"昨天 · {wd}";

        if (targetDate.Year != today.Year)
        {
            return $"{targetDate.Year.ToString(CultureInfo.InvariantCulture)}年{targetDate.Month.ToString(CultureInfo.InvariantCulture)}月{targetDate.Day.ToString(CultureInfo.InvariantCulture)}日 · {wd}";
        }

        return $"{targetDate.Month.ToString(CultureInfo.InvariantCulture)}月{targetDate.Day.ToString(CultureInfo.InvariantCulture)}日 · {wd}";
    }

    /// <summary>
    /// Formats an overdue duration relative to <paramref name="nowMs"/>: "逾期 15 分钟" / "逾期 2 小时" / "逾期 3 天".
    /// </summary>
    public static string FormatOverdueDuration(long targetMs, long nowMs)
    {
        long diffMs = Math.Max(0, nowMs - targetMs);
        long totalMinutes = diffMs / 60_000L;
        if (totalMinutes < 1)
        {
            return "刚刚到期";
        }

        if (totalMinutes < 60)
        {
            return $"逾期 {totalMinutes.ToString(CultureInfo.InvariantCulture)} 分钟";
        }

        long totalHours = totalMinutes / 60;
        if (totalHours < 24)
        {
            return $"逾期 {totalHours.ToString(CultureInfo.InvariantCulture)} 小时";
        }

        long totalDays = totalHours / 24;
        return $"逾期 {totalDays.ToString(CultureInfo.InvariantCulture)} 天";
    }

    /// <summary>
    /// Formats countdown seconds as mm:ss, or h:mm:ss when >= 1 hour (I-12 / N-50).
    /// </summary>
    public static string FormatTimerSeconds(long totalSeconds)
    {
        long clamped = Math.Max(0, totalSeconds);
        long hours = clamped / 3600;
        long minutes = (clamped % 3600) / 60;
        long seconds = clamped % 60;
        return hours > 0
            ? string.Format(CultureInfo.InvariantCulture, "{0}:{1:D2}:{2:D2}", hours, minutes, seconds)
            : string.Format(CultureInfo.InvariantCulture, "{0:D2}:{1:D2}", minutes, seconds);
    }

    /// <summary>
    /// Formats clock time HH:mm (InvariantCulture).
    /// </summary>
    public static string FormatClockTime(long utcMs, TimeZoneInfo? targetTz = null)
    {
        TimeZoneInfo tz = targetTz ?? TimeZoneInfo.Local;
        DateTimeOffset target = TimeZoneHelper.UtcMsToZoned(utcMs, tz);
        return target.ToString("HH:mm", CultureInfo.InvariantCulture);
    }

    /// <summary>
    /// Formats a minutes-of-day value (0..1439) as HH:mm (InvariantCulture).
    /// </summary>
    public static string FormatMinutesOfDay(int? minutes, int fallbackMinutes = 540)
    {
        int m = Math.Clamp(minutes ?? fallbackMinutes, 0, 1439);
        return string.Format(CultureInfo.InvariantCulture, "{0:D2}:{1:D2}", m / 60, m % 60);
    }

    /// <summary>
    /// N-52: Diagnostics event log timestamp — shows HH:mm:ss for today, and M/d HH:mm:ss (or yyyy/M/d HH:mm:ss across years) for earlier days.
    /// </summary>
    public static string FormatDiagnosticLogTime(long utcMs, DateTimeOffset? nowLocal = null)
    {
        DateTimeOffset now = nowLocal ?? DateTimeOffset.Now;
        DateTimeOffset local = DateTimeOffset.FromUnixTimeMilliseconds(utcMs).ToLocalTime();
        DateOnly today = DateOnly.FromDateTime(now.DateTime);
        DateOnly logDate = DateOnly.FromDateTime(local.DateTime);

        string hms = local.ToString("HH:mm:ss", CultureInfo.InvariantCulture);
        if (logDate == today)
        {
            return hms;
        }

        if (local.Year != now.Year)
        {
            return string.Format(CultureInfo.InvariantCulture, "{0}/{1:D2}/{2:D2} {3}", local.Year, local.Month, local.Day, hms);
        }

        return string.Format(CultureInfo.InvariantCulture, "{0:D2}/{1:D2} {2}", local.Month, local.Day, hms);
    }

    /// <summary>
    /// Formats a duration in minutes using unified terminology ("分钟", I-19).
    /// </summary>
    public static string FormatDurationMinutes(int minutes)
    {
        int m = Math.Max(1, minutes);
        if (m >= 1440 && m % 1440 == 0)
        {
            return $"{(m / 1440).ToString(CultureInfo.InvariantCulture)} 天";
        }

        if (m >= 60 && m % 60 == 0)
        {
            return $"{(m / 60).ToString(CultureInfo.InvariantCulture)} 小时";
        }

        return $"{m.ToString(CultureInfo.InvariantCulture)} 分钟";
    }
}
