using System.Globalization;
using System.Text.Json;
using System.Text.RegularExpressions;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Core.Ai;

public static partial class OfflineNaturalLanguageParser
{
    // =========================================================================
    // RRule Parsing & Anchor Date Computation
    // =========================================================================

    private static bool TryParseRRuleClause(
        ref string working,
        long nowMs,
        DateOnly localToday,
        TimeZoneInfo tz,
        out string rrule,
        out string anchorIso,
        out int timeOfDayMinutes)
    {
        // 1. Weekly: 每(周|星期|礼拜)([一二三四五六日天、,，和与]+)
        Match weekly = WeeklyRegex().Match(working);
        if (weekly.Success)
        {
            List<string> byDays = ParseWeekdayList(weekly.Groups["days"].Value);
            if (byDays.Count > 0)
            {
                working = RemoveSpan(working, weekly.Index, weekly.Length);
                timeOfDayMinutes = ExtractClockTimeAndStrip(ref working, DefaultTimeOfDayMinutes, out _);
                rrule = $"FREQ=WEEKLY;BYDAY={string.Join(',', byDays)}";

                // Find first date >= localToday whose weekday is in byDays and datetime >= nowMs
                var targetDowSet = new HashSet<DayOfWeek>(byDays.Select(MapRRuleDayToDayOfWeek));
                DateOnly candidate = localToday;
                long chosenMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday, timeOfDayMinutes, tz);
                for (int offset = 0; offset <= 14; offset++)
                {
                    DateOnly d = localToday.AddDays(offset);
                    if (!targetDowSet.Contains(d.DayOfWeek))
                    {
                        continue;
                    }

                    long ms = TimeZoneHelper.LocalDateTimeToUtcMs(d, timeOfDayMinutes, tz);
                    if (ms >= nowMs)
                    {
                        candidate = d;
                        chosenMs = ms;
                        break;
                    }
                }

                _ = candidate;
                anchorIso = FormatIso(chosenMs, tz);
                return true;
            }
        }

        // 2. Daily: 每天 / 每日
        Match daily = DailyRegex().Match(working);
        if (daily.Success)
        {
            working = RemoveSpan(working, daily.Index, daily.Length);
            timeOfDayMinutes = ExtractClockTimeAndStrip(ref working, DefaultTimeOfDayMinutes, out _);
            rrule = "FREQ=DAILY";

            long todayMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday, timeOfDayMinutes, tz);
            long chosenMs = todayMs >= nowMs
                ? todayMs
                : TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddDays(1), timeOfDayMinutes, tz);
            anchorIso = FormatIso(chosenMs, tz);
            return true;
        }

        // 3. Monthly last day: 每月最后一天
        Match monthlyLast = MonthlyLastDayRegex().Match(working);
        if (monthlyLast.Success)
        {
            working = RemoveSpan(working, monthlyLast.Index, monthlyLast.Length);
            timeOfDayMinutes = ExtractClockTimeAndStrip(ref working, DefaultTimeOfDayMinutes, out _);
            rrule = "FREQ=MONTHLY;BYMONTHDAY=-1";

            int lastDayThisMonth = DateTime.DaysInMonth(localToday.Year, localToday.Month);
            var thisMonthLast = new DateOnly(localToday.Year, localToday.Month, lastDayThisMonth);
            long thisMs = TimeZoneHelper.LocalDateTimeToUtcMs(thisMonthLast, timeOfDayMinutes, tz);
            long chosenMs;
            if (thisMs >= nowMs)
            {
                chosenMs = thisMs;
            }
            else
            {
                DateOnly nextMonth = new DateOnly(localToday.Year, localToday.Month, 1).AddMonths(1);
                var nextMonthLast = new DateOnly(nextMonth.Year, nextMonth.Month, DateTime.DaysInMonth(nextMonth.Year, nextMonth.Month));
                chosenMs = TimeZoneHelper.LocalDateTimeToUtcMs(nextMonthLast, timeOfDayMinutes, tz);
            }

            anchorIso = FormatIso(chosenMs, tz);
            return true;
        }

        // 4. Monthly day: 每月(\d{1,2})[号日]?
        Match monthlyDay = MonthlyDayRegex().Match(working);
        if (monthlyDay.Success)
        {
            int day = Math.Clamp(int.Parse(monthlyDay.Groups["day"].Value, CultureInfo.InvariantCulture), 1, 31);
            working = RemoveSpan(working, monthlyDay.Index, monthlyDay.Length);
            timeOfDayMinutes = ExtractClockTimeAndStrip(ref working, DefaultTimeOfDayMinutes, out _);
            rrule = $"FREQ=MONTHLY;BYMONTHDAY={day}";

            long chosenMs = FindFirstMonthlyDayAnchor(localToday, day, timeOfDayMinutes, nowMs, tz);
            anchorIso = FormatIso(chosenMs, tz);
            return true;
        }

        // 5. Yearly: 每年(\d{1,2})月(\d{1,2})[号日]?
        Match yearly = YearlyDateRegex().Match(working);
        if (yearly.Success)
        {
            int month = Math.Clamp(int.Parse(yearly.Groups["month"].Value, CultureInfo.InvariantCulture), 1, 12);
            int day = Math.Clamp(int.Parse(yearly.Groups["day"].Value, CultureInfo.InvariantCulture), 1, 31);
            working = RemoveSpan(working, yearly.Index, yearly.Length);
            timeOfDayMinutes = ExtractClockTimeAndStrip(ref working, DefaultTimeOfDayMinutes, out _);
            rrule = $"FREQ=YEARLY;BYMONTH={month};BYMONTHDAY={day}";

            int clampedDayThisYear = Math.Min(day, DateTime.DaysInMonth(localToday.Year, month));
            var thisYearDate = new DateOnly(localToday.Year, month, clampedDayThisYear);
            long thisYearMs = TimeZoneHelper.LocalDateTimeToUtcMs(thisYearDate, timeOfDayMinutes, tz);
            long chosenMs;
            if (thisYearMs >= nowMs)
            {
                chosenMs = thisYearMs;
            }
            else
            {
                int nextYear = localToday.Year + 1;
                int clampedDayNextYear = Math.Min(day, DateTime.DaysInMonth(nextYear, month));
                chosenMs = TimeZoneHelper.LocalDateTimeToUtcMs(new DateOnly(nextYear, month, clampedDayNextYear), timeOfDayMinutes, tz);
            }

            anchorIso = FormatIso(chosenMs, tz);
            return true;
        }

        rrule = string.Empty;
        anchorIso = string.Empty;
        timeOfDayMinutes = DefaultTimeOfDayMinutes;
        return false;
    }

    private static long FindFirstMonthlyDayAnchor(DateOnly localToday, int day, int timeOfDayMinutes, long nowMs, TimeZoneInfo tz)
    {
        for (int addMonths = 0; addMonths <= 12; addMonths++)
        {
            DateOnly monthStart = new DateOnly(localToday.Year, localToday.Month, 1).AddMonths(addMonths);
            int maxDay = DateTime.DaysInMonth(monthStart.Year, monthStart.Month);
            if (day > maxDay)
            {
                continue;
            }

            var candidate = new DateOnly(monthStart.Year, monthStart.Month, day);
            long ms = TimeZoneHelper.LocalDateTimeToUtcMs(candidate, timeOfDayMinutes, tz);
            if (ms >= nowMs)
            {
                return ms;
            }
        }

        return TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddMonths(1), timeOfDayMinutes, tz);
    }

    // =========================================================================
    // One-shot Date & Time Extraction
    // =========================================================================

    private static long? TryExtractOneShotDateTime(
        ref string working,
        long nowMs,
        DateTimeOffset localNow,
        DateOnly localToday,
        TimeZoneInfo tz)
    {
        // 1. Relative offset: "10分钟后", "半小时后", "2小时后", "3天后"
        Match relMatch = RelativeOffsetRegex().Match(working);
        if (relMatch.Success)
        {
            string qtyStr = relMatch.Groups["qty"].Value;
            string unit = relMatch.Groups["unit"].Value;
            long deltaMs = 0;

            if (qtyStr == "半")
            {
                deltaMs = unit switch
                {
                    "小时" or "个小时" => 30 * 60_000L,
                    "天" => 12 * 3_600_000L,
                    _ => 30_000L
                };
            }
            else if (ParseChineseOrArabicInt(qtyStr) is int qty && qty > 0)
            {
                deltaMs = unit switch
                {
                    "分钟" or "分" => qty * 60_000L,
                    "小时" or "个小时" => qty * 3_600_000L,
                    "天" => qty * 86_400_000L,
                    _ => 0
                };
            }

            if (deltaMs > 0)
            {
                working = RemoveSpan(working, relMatch.Index, relMatch.Length);
                return nowMs + deltaMs;
            }
        }

        // 2. Date component (explicit date / relative day / relative weekday)
        DateOnly? parsedDate = null;
        string? impliedPeriod = null; // e.g., "今晚" -> evening, "明早" -> morning

        if (TryExtractExplicitDate(working, localToday, out DateOnly expDate, out Match? expDateMatch) && expDateMatch is not null)
        {
            parsedDate = expDate;
            working = RemoveSpan(working, expDateMatch.Index, expDateMatch.Length);
        }
        else if (TryExtractRelativeDay(working, localToday, out DateOnly relDate, out string? relPeriod, out Match? relDayMatch) && relDayMatch is not null)
        {
            parsedDate = relDate;
            impliedPeriod = relPeriod;
            working = RemoveSpan(working, relDayMatch.Index, relDayMatch.Length);
        }
        else if (TryExtractRelativeWeekday(working, localToday, out DateOnly wdDate, out Match? wdMatch) && wdMatch is not null)
        {
            parsedDate = wdDate;
            working = RemoveSpan(working, wdMatch.Index, wdMatch.Length);
        }

        // 3. Clock time component
        bool hasClock = TryExtractClockTime(working, out int clockMinutes, out bool hasExplicitPeriod, out _, out Match? clockMatch);
        if (hasClock && clockMatch is not null)
        {
            if (!hasExplicitPeriod && impliedPeriod == "evening" && clockMinutes is >= 60 and < 12 * 60)
            {
                clockMinutes += 12 * 60;
            }

            working = RemoveSpan(working, clockMatch.Index, clockMatch.Length);
        }

        if (!parsedDate.HasValue && !hasClock)
        {
            return null;
        }

        int finalTod;
        if (hasClock)
        {
            finalTod = clockMinutes;
        }
        else
        {
            finalTod = impliedPeriod switch
            {
                "evening" => 20 * 60,
                "afternoon" => 15 * 60,
                _ => DefaultTimeOfDayMinutes
            };
        }

        DateOnly finalDate;
        if (parsedDate.HasValue)
        {
            finalDate = parsedDate.Value;
        }
        else
        {
            long todayCandidateMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday, finalTod, tz);
            finalDate = todayCandidateMs >= nowMs ? localToday : localToday.AddDays(1);
        }

        _ = localNow;
        return TimeZoneHelper.LocalDateTimeToUtcMs(finalDate, finalTod, tz);
    }

    private static bool TryExtractExplicitDate(string text, DateOnly localToday, out DateOnly date, out Match? match)
    {
        Match m = ExplicitDateRegex().Match(text);
        if (!m.Success)
        {
            date = default;
            match = null;
            return false;
        }

        int month = int.Parse(m.Groups["month"].Value, CultureInfo.InvariantCulture);
        int day = int.Parse(m.Groups["day"].Value, CultureInfo.InvariantCulture);
        if (month is < 1 or > 12 || day is < 1 or > 31)
        {
            date = default;
            match = null;
            return false;
        }

        int year;
        if (m.Groups["year"].Success)
        {
            year = int.Parse(m.Groups["year"].Value, CultureInfo.InvariantCulture);
        }
        else
        {
            year = localToday.Year;
            int clamped = Math.Min(day, DateTime.DaysInMonth(year, month));
            var candidate = new DateOnly(year, month, clamped);
            if (candidate < localToday)
            {
                year++;
            }
        }

        int validDay = Math.Min(day, DateTime.DaysInMonth(year, month));
        date = new DateOnly(year, month, validDay);
        match = m;
        return true;
    }

    private static bool TryExtractRelativeDay(
        string text,
        DateOnly localToday,
        out DateOnly date,
        out string? impliedPeriod,
        out Match? match)
    {
        Match m = RelativeDayRegex().Match(text);
        if (!m.Success)
        {
            date = default;
            impliedPeriod = null;
            match = null;
            return false;
        }

        string word = m.Value;
        (date, impliedPeriod) = word switch
        {
            "大后天" => (localToday.AddDays(3), null),
            "后天" => (localToday.AddDays(2), null),
            "明早" or "明天早上" => (localToday.AddDays(1), "morning"),
            "明晚" or "明天晚上" => (localToday.AddDays(1), "evening"),
            "明天" => (localToday.AddDays(1), null),
            "今晚" or "今天晚上" => (localToday, "evening"),
            "今天" or "今日" => (localToday, null),
            _ => (localToday, null)
        };

        match = m;
        return true;
    }

    private static bool TryExtractRelativeWeekday(string text, DateOnly localToday, out DateOnly date, out Match? match)
    {
        Match m = RelativeWeekdayRegex().Match(text);
        if (!m.Success)
        {
            date = default;
            match = null;
            return false;
        }

        string prefix = m.Groups["prefix"].Value;
        char dayChar = m.Groups["day"].Value[0];
        int targetIsoDow = ChineseWeekdayToIsoDow(dayChar); // Mon=1..Sun=7
        if (targetIsoDow == 0)
        {
            date = default;
            match = null;
            return false;
        }

        int todayIsoDow = localToday.DayOfWeek == DayOfWeek.Sunday ? 7 : (int)localToday.DayOfWeek;
        DateOnly mondayOfThisWeek = localToday.AddDays(-(todayIsoDow - 1));

        if (prefix == "下")
        {
            date = mondayOfThisWeek.AddDays(7 + (targetIsoDow - 1));
        }
        else if (prefix is "这" or "本")
        {
            date = mondayOfThisWeek.AddDays(targetIsoDow - 1);
        }
        else
        {
            int delta = (targetIsoDow - todayIsoDow + 7) % 7;
            date = localToday.AddDays(delta);
        }

        match = m;
        return true;
    }

    private static int ExtractClockTimeAndStrip(ref string working, int defaultMinutes, out bool found)
    {
        if (TryExtractClockTime(working, out int minutes, out _, out _, out Match? m) && m is not null)
        {
            working = RemoveSpan(working, m.Index, m.Length);
            found = true;
            return minutes;
        }

        found = false;
        return defaultMinutes;
    }

    private static bool TryExtractClockTime(
        string text,
        out int timeOfDayMinutes,
        out bool hasExplicitPeriod,
        out string? periodWord,
        out Match? match)
    {
        // Format 1: [period] HH:mm
        Match colon = ColonTimeRegex().Match(text);
        if (colon.Success)
        {
            string period = colon.Groups["period"].Value;
            int hour = int.Parse(colon.Groups["hour"].Value, CultureInfo.InvariantCulture);
            int minute = int.Parse(colon.Groups["min"].Value, CultureInfo.InvariantCulture);
            if (hour is >= 0 and <= 23 && minute is >= 0 and <= 59)
            {
                hour = AdjustHourForPeriod(hour, period);
                timeOfDayMinutes = hour * 60 + minute;
                hasExplicitPeriod = !string.IsNullOrEmpty(period);
                periodWord = hasExplicitPeriod ? period : null;
                match = colon;
                return true;
            }
        }

        // Format 2: [period] X点(半|一刻|三刻|Y分?)?
        Match zh = ChineseClockTimeRegex().Match(text);
        if (zh.Success)
        {
            string period = zh.Groups["period"].Value;
            int? parsedHour = ParseChineseOrArabicInt(zh.Groups["hour"].Value);
            if (parsedHour.HasValue && parsedHour.Value is >= 0 and <= 23)
            {
                int hour = AdjustHourForPeriod(parsedHour.Value, period);
                int minute = 0;

                if (zh.Groups["half"].Success)
                {
                    minute = 30;
                }
                else if (zh.Groups["quarter"].Success)
                {
                    minute = zh.Groups["quarter"].Value == "三刻" ? 45 : 15;
                }
                else if (zh.Groups["min"].Success)
                {
                    minute = Math.Clamp(ParseChineseOrArabicInt(zh.Groups["min"].Value) ?? 0, 0, 59);
                }

                timeOfDayMinutes = hour * 60 + minute;
                hasExplicitPeriod = !string.IsNullOrEmpty(period);
                periodWord = hasExplicitPeriod ? period : null;
                match = zh;
                return true;
            }
        }

        timeOfDayMinutes = DefaultTimeOfDayMinutes;
        hasExplicitPeriod = false;
        periodWord = null;
        match = null;
        return false;
    }

    private static int AdjustHourForPeriod(int hour, string period)
    {
        if (string.IsNullOrEmpty(period))
        {
            return hour;
        }

        return period switch
        {
            "下午" or "午后" or "晚上" or "傍晚" or "夜里" or "夜间" or "晚间" =>
                hour is >= 1 and <= 11 ? hour + 12 : hour,
            "中午" =>
                hour is >= 1 and <= 4 ? hour + 12 : hour,
            "凌晨" or "半夜" =>
                hour == 12 ? 0 : hour,
            _ => hour
        };
    }

    // =========================================================================
    // Duration, Lunar, Weekday & Number Helpers
    // =========================================================================

    private static bool TryExtractDurationMinutes(string text, out int minutes, out Match? match)
    {
        Match m = DurationRegex().Match(text);
        if (!m.Success)
        {
            minutes = 0;
            match = null;
            return false;
        }

        string qtyStr = m.Groups["qty"].Value;
        string unit = m.Groups["unit"].Value;
        int total;

        if (qtyStr == "半")
        {
            total = unit switch
            {
                "天" => 720,
                "小时" or "个小时" => 30,
                _ => 1
            };
        }
        else
        {
            int? qty = ParseChineseOrArabicInt(qtyStr);
            if (!qty.HasValue || qty.Value <= 0)
            {
                minutes = 0;
                match = null;
                return false;
            }

            total = unit switch
            {
                "天" => qty.Value * 1440,
                "小时" or "个小时" => qty.Value * 60,
                _ => qty.Value
            };
        }

        minutes = Math.Max(1, total);
        match = m;
        return true;
    }

    private static List<int> ExtractAllDurationMinutes(string text)
    {
        var list = new List<int>();
        foreach (Match m in DurationRegex().Matches(text))
        {
            string qtyStr = m.Groups["qty"].Value;
            string unit = m.Groups["unit"].Value;
            int mins;
            if (qtyStr == "半")
            {
                mins = unit switch
                {
                    "天" => 720,
                    "小时" or "个小时" => 30,
                    _ => 0
                };
            }
            else
            {
                int? qty = ParseChineseOrArabicInt(qtyStr);
                if (!qty.HasValue || qty.Value <= 0)
                {
                    continue;
                }

                mins = unit switch
                {
                    "天" => qty.Value * 1440,
                    "小时" or "个小时" => qty.Value * 60,
                    _ => qty.Value
                };
            }

            if (mins > 0)
            {
                list.Add(mins);
            }
        }

        return list.Distinct().OrderDescending().ToList();
    }

    private static List<string> ParseWeekdayList(string rawDays)
    {
        var seen = new HashSet<string>(StringComparer.Ordinal);
        foreach (char ch in rawDays)
        {
            string? code = ch switch
            {
                '一' or '1' => "MO",
                '二' or '2' => "TU",
                '三' or '3' => "WE",
                '四' or '4' => "TH",
                '五' or '5' => "FR",
                '六' or '6' => "SA",
                '日' or '天' or '7' => "SU",
                _ => null
            };
            if (code is not null)
            {
                seen.Add(code);
            }
        }

        return OrderedRRuleDays.Where(seen.Contains).ToList();
    }

    private static DayOfWeek MapRRuleDayToDayOfWeek(string code) => code switch
    {
        "MO" => DayOfWeek.Monday,
        "TU" => DayOfWeek.Tuesday,
        "WE" => DayOfWeek.Wednesday,
        "TH" => DayOfWeek.Thursday,
        "FR" => DayOfWeek.Friday,
        "SA" => DayOfWeek.Saturday,
        "SU" => DayOfWeek.Sunday,
        _ => DayOfWeek.Monday
    };

    private static int ChineseWeekdayToIsoDow(char ch) => ch switch
    {
        '一' => 1,
        '二' => 2,
        '三' => 3,
        '四' => 4,
        '五' => 5,
        '六' => 6,
        '日' or '天' => 7,
        _ => 0
    };

    private static int? ParseLunarMonth(string token) => token switch
    {
        "正" => 1,
        "冬" => 11,
        "腊" => 12,
        _ => ParseChineseOrArabicInt(token) is int m and >= 1 and <= 12 ? m : null
    };

    private static int? ParseLunarDay(string token)
    {
        if (string.IsNullOrWhiteSpace(token))
        {
            return null;
        }

        string s = token.Trim();
        if (s.StartsWith('初'))
        {
            s = s[1..];
        }
        else if (s.StartsWith('廿'))
        {
            if (s.Length == 1)
            {
                return 20;
            }

            int? units = ParseChineseDigit(s[1]);
            return units.HasValue ? 20 + units.Value : null;
        }

        int? val = ParseChineseOrArabicInt(s);
        return val is >= 1 and <= 30 ? val : null;
    }

    private static int? ParseChineseOrArabicInt(string token)
    {
        if (string.IsNullOrWhiteSpace(token))
        {
            return null;
        }

        string s = token.Trim();
        while (s.Length > 1 && (s[0] == '零' || s[0] == '〇'))
        {
            s = s[1..];
        }

        if (int.TryParse(s, NumberStyles.Integer, CultureInfo.InvariantCulture, out int arabic))
        {
            return arabic;
        }

        if (s == "十")
        {
            return 10;
        }

        if (s.Length == 1)
        {
            return ParseChineseDigit(s[0]);
        }

        int tenIdx = s.IndexOf('十');
        if (tenIdx >= 0)
        {
            int tens = tenIdx == 0 ? 1 : (ParseChineseDigit(s[0]) ?? 0);
            int ones = tenIdx + 1 < s.Length ? (ParseChineseDigit(s[tenIdx + 1]) ?? 0) : 0;
            return tens * 10 + ones;
        }

        // Plain digit sequence like "一五"
        int acc = 0;
        foreach (char c in s)
        {
            int? d = ParseChineseDigit(c);
            if (!d.HasValue)
            {
                return null;
            }

            acc = acc * 10 + d.Value;
        }

        return acc;
    }

    private static int? ParseChineseDigit(char c) => c switch
    {
        '零' or '〇' => 0,
        '一' => 1,
        '二' or '两' or '俩' => 2,
        '三' => 3,
        '四' => 4,
        '五' => 5,
        '六' => 6,
        '七' => 7,
        '八' => 8,
        '九' => 9,
        _ => null
    };
}
