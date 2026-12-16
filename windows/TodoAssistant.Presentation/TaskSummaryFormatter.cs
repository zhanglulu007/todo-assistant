using System.Globalization;
using System.Text.RegularExpressions;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Presentation;

/// <summary>
/// I-12 / N-51: Rewritten deterministic schedule and RFC 5545 RRULE summary formatter.
/// Fixes "每周周日" -> "每周日", handles multi-day BYMONTHDAY, UNTIL, COUNT, BYMONTH, ordinal BYDAY,
/// never fabricates a time when DueAtMs is null, and falls back to "自定义规则" for complex rules.
/// </summary>
public static partial class TaskSummaryFormatter
{
    private static readonly string[] LunarMonths =
        ["", "正月", "二月", "三月", "四月", "五月", "六月", "七月", "八月", "九月", "十月", "冬月", "腊月"];

    private static readonly string[] LunarDays =
    [
        "", "初一", "初二", "初三", "初四", "初五", "初六", "初七", "初八", "初九", "初十",
        "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十",
        "廿一", "廿二", "廿三", "廿四", "廿五", "廿六", "廿七", "廿八", "廿九", "三十"
    ];

    private static readonly HashSet<string> SupportedRRuleKeys = new(StringComparer.OrdinalIgnoreCase)
    {
        "FREQ", "INTERVAL", "BYDAY", "BYMONTHDAY", "BYMONTH", "BYSETPOS", "COUNT", "UNTIL", "WKST"
    };

    [GeneratedRegex(@"^([+-]?\d+)?(MO|TU|WE|TH|FR|SA|SU)$", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex ByDayTokenRegex();

    public static string FormatTimeOfDay(int? minutes) =>
        RelativeTimeFormatter.FormatMinutesOfDay(minutes);

    public static string FormatScheduleSummary(TaskItem task, DateTimeOffset? nowLocal = null)
    {
        TimeZoneInfo taskTz = TimeZoneHelper.ResolveTimeZone(task.Timezone);
        return task.TriggerType switch
        {
            TriggerType.Once => task.DueAtMs.HasValue
                ? RelativeTimeFormatter.FormatRelativeDateTime(task.DueAtMs.Value, nowLocal, taskTz)
                : "未设提醒时间",

            TriggerType.RRule => FormatRRuleWithOptionalTime(task, taskTz, nowLocal),

            TriggerType.Interval => task.TimeOfDayMinutes.HasValue
                ? $"完成后每隔 {Math.Max(1, task.IntervalDays ?? 1)} 天 · {FormatTimeOfDay(task.TimeOfDayMinutes)}"
                : $"完成后每隔 {Math.Max(1, task.IntervalDays ?? 1)} 天",

            TriggerType.Timer => $"倒计时 {Math.Max(1, task.TimerMinutes ?? 1)} 分钟",

            TriggerType.Deadline => FormatDeadlineSummary(task, taskTz, nowLocal),

            TriggerType.Lunar => FormatLunarSummary(task),

            TriggerType.Workday => task.TimeOfDayMinutes.HasValue
                ? $"法定工作日 · {FormatTimeOfDay(task.TimeOfDayMinutes)}"
                : "法定工作日",

            TriggerType.Inbox => "收件箱",

            _ => task.TriggerType.ToDisplayName()
        };
    }

    private static string FormatRRuleWithOptionalTime(TaskItem task, TimeZoneInfo taskTz, DateTimeOffset? nowLocal)
    {
        if (string.IsNullOrWhiteSpace(task.RRule))
        {
            return "固定周期";
        }

        string ruleText = FormatRRuleSummary(task.RRule, nowLocal);
        string? timeText = null;
        if (task.TimeOfDayMinutes.HasValue)
        {
            timeText = FormatTimeOfDay(task.TimeOfDayMinutes);
        }
        else if (task.DueAtMs.HasValue)
        {
            timeText = RelativeTimeFormatter.FormatClockTime(task.DueAtMs.Value, taskTz);
        }

        // N-51: Never fabricate a default time when neither TimeOfDayMinutes nor DueAtMs exists.
        return string.IsNullOrEmpty(timeText) ? ruleText : $"{ruleText} {timeText}";
    }

    private static string FormatDeadlineSummary(TaskItem task, TimeZoneInfo taskTz, DateTimeOffset? nowLocal)
    {
        string due = task.DueAtMs.HasValue
            ? RelativeTimeFormatter.FormatRelativeDateTime(task.DueAtMs.Value, nowLocal, taskTz)
            : "未设截止日";
        IReadOnlyList<int> leads = task.GetLeadReminders();
        if (leads.Count == 0)
        {
            return $"截止 {due}";
        }

        string leadStr = string.Join("、", leads.Select(FormatLeadShort));
        return $"截止 {due}（提前 {leadStr}）";
    }

    public static string FormatLeadShort(int min)
    {
        if (min >= 1440 && min % 1440 == 0) return $"{min / 1440} 天";
        if (min >= 60 && min % 60 == 0) return $"{min / 60} 小时";
        return $"{min} 分钟";
    }

    private static string FormatLunarSummary(TaskItem task)
    {
        int m = Math.Clamp(task.LunarMonth ?? 1, 1, 12);
        int d = Math.Clamp(task.LunarDay ?? 1, 1, 30);
        string leap = task.LunarIsLeap ? "闰" : string.Empty;
        string timePart = task.TimeOfDayMinutes.HasValue ? $" {FormatTimeOfDay(task.TimeOfDayMinutes)}" : string.Empty;
        return $"每年农历 {leap}{LunarMonths[m]}{LunarDays[d]}{timePart}";
    }

    public static string FormatRRuleSummary(string? rrule, DateTimeOffset? nowLocal = null)
    {
        if (string.IsNullOrWhiteSpace(rrule))
        {
            return "未设周期";
        }

        string upper = rrule.Trim().ToUpperInvariant();
        if (upper.StartsWith("RRULE:", StringComparison.Ordinal))
        {
            upper = upper["RRULE:".Length..].Trim();
        }

        var parts = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (string kv in upper.Split(';', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
        {
            int eq = kv.IndexOf('=');
            if (eq <= 0 || eq == kv.Length - 1)
            {
                return "自定义规则";
            }

            string key = kv[..eq];
            string val = kv[(eq + 1)..];
            if (!SupportedRRuleKeys.Contains(key))
            {
                return "自定义规则";
            }

            parts[key] = val;
        }

        if (parts.ContainsKey("BYSETPOS"))
        {
            return "自定义规则";
        }

        int interval = 1;
        if (parts.TryGetValue("INTERVAL", out string? intStr))
        {
            if (!int.TryParse(intStr, NumberStyles.Integer, CultureInfo.InvariantCulture, out int iv) || iv < 1)
            {
                return "自定义规则";
            }

            interval = iv;
        }

        int count = 0;
        if (parts.TryGetValue("COUNT", out string? cntStr) &&
            int.TryParse(cntStr, NumberStyles.Integer, CultureInfo.InvariantCulture, out int c) && c > 0)
        {
            count = c;
        }

        string freq = parts.GetValueOrDefault("FREQ", string.Empty);
        string? core = freq switch
        {
            "DAILY" => interval == 1 ? "每天" : $"每 {interval} 天",
            "WEEKLY" => FormatWeeklyPart(interval, parts.GetValueOrDefault("BYDAY")),
            "MONTHLY" => FormatMonthlyPart(interval, parts.GetValueOrDefault("BYMONTHDAY"), parts.GetValueOrDefault("BYDAY")),
            "YEARLY" => FormatYearlyPart(interval, parts.GetValueOrDefault("BYMONTH"), parts.GetValueOrDefault("BYMONTHDAY"), parts.GetValueOrDefault("BYDAY")),
            _ => null
        };

        if (core is null)
        {
            return "自定义规则";
        }

        var suffix = new List<string>();
        if (parts.TryGetValue("UNTIL", out string? untilRaw))
        {
            string? untilFormatted = FormatUntilDate(untilRaw, nowLocal);
            if (!string.IsNullOrEmpty(untilFormatted))
            {
                suffix.Add($"至 {untilFormatted}");
            }
        }

        if (count > 0)
        {
            suffix.Add($"共 {count} 次");
        }

        return suffix.Count == 0 ? core : $"{core}（{string.Join("，", suffix)}）";
    }

    private static string? FormatWeeklyPart(int interval, string? byDay)
    {
        if (string.IsNullOrWhiteSpace(byDay))
        {
            return interval == 1 ? "每周" : interval == 2 ? "每两周" : $"每 {interval} 周";
        }

        string[] tokens = byDay.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
        var labels = new List<string>(tokens.Length);
        foreach (string tok in tokens)
        {
            Match m = ByDayTokenRegex().Match(tok);
            if (!m.Success || !string.IsNullOrEmpty(m.Groups[1].Value))
            {
                return null; // Ordinal BYDAY on weekly is custom.
            }

            labels.Add(MapWeekdayShortChar(m.Groups[2].Value));
        }

        if (labels.Count == 0)
        {
            return interval == 1 ? "每周" : $"每 {interval} 周";
        }

        // N-51: "每周日" / "每周一、三、五" (never "每周周日"!).
        string dayJoined = string.Join("、", labels);
        return interval == 1
            ? $"每周{dayJoined}"
            : interval == 2
                ? $"每两周周{dayJoined}"
                : $"每 {interval} 周周{dayJoined}";
    }

    private static string? FormatMonthlyPart(int interval, string? byMonthDay, string? byDay)
    {
        string prefix = interval == 1 ? "每月" : $"每 {interval} 个月";

        if (!string.IsNullOrWhiteSpace(byMonthDay))
        {
            string[] dayTokens = byMonthDay.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
            var parsedDays = new List<string>(dayTokens.Length);
            foreach (string dt in dayTokens)
            {
                if (dt == "-1")
                {
                    parsedDays.Add("最后一天");
                }
                else if (int.TryParse(dt, NumberStyles.Integer, CultureInfo.InvariantCulture, out int day) && day is >= 1 and <= 31)
                {
                    parsedDays.Add($"{day} 日");
                }
                else
                {
                    return null;
                }
            }

            string joined = parsedDays.Count switch
            {
                1 => parsedDays[0],
                2 => $"{parsedDays[0]}和 {parsedDays[1]}",
                _ => string.Join("、", parsedDays)
            };
            return joined == "最后一天" ? $"{prefix}{joined}" : $"{prefix} {joined}";
        }

        if (!string.IsNullOrWhiteSpace(byDay))
        {
            string[] tokens = byDay.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
            if (tokens.Length == 1)
            {
                Match m = ByDayTokenRegex().Match(tokens[0]);
                if (m.Success)
                {
                    string ord = m.Groups[1].Value;
                    string wd = $"周{MapWeekdayShortChar(m.Groups[2].Value)}";
                    if (ord == "-1") return $"{prefix}最后一个{wd}";
                    if (int.TryParse(ord, NumberStyles.Integer, CultureInfo.InvariantCulture, out int n) && n is >= 1 and <= 5)
                    {
                        return $"{prefix}第 {n} 个{wd}";
                    }
                    if (string.IsNullOrEmpty(ord)) return $"{prefix}{wd}";
                }
            }

            return null;
        }

        return prefix;
    }

    private static string? FormatYearlyPart(int interval, string? byMonth, string? byMonthDay, string? byDay)
    {
        if (!string.IsNullOrWhiteSpace(byDay))
        {
            return null;
        }

        string prefix = interval == 1 ? "每年" : $"每 {interval} 年";
        if (string.IsNullOrWhiteSpace(byMonth))
        {
            return prefix;
        }

        if (!int.TryParse(byMonth, NumberStyles.Integer, CultureInfo.InvariantCulture, out int month) || month is < 1 or > 12)
        {
            return null;
        }

        if (!string.IsNullOrWhiteSpace(byMonthDay))
        {
            if (byMonthDay == "-1")
            {
                return $"{prefix} {month} 月最后一天";
            }

            if (int.TryParse(byMonthDay, NumberStyles.Integer, CultureInfo.InvariantCulture, out int day) && day is >= 1 and <= 31)
            {
                return $"{prefix} {month} 月 {day} 日";
            }

            return null;
        }

        return $"{prefix} {month} 月";
    }

    private static string? FormatUntilDate(string raw, DateTimeOffset? nowLocal)
    {
        string cleaned = raw.Trim().ToUpperInvariant();
        DateOnly date;
        if (cleaned.Length >= 8 &&
            int.TryParse(cleaned[0..4], NumberStyles.Integer, CultureInfo.InvariantCulture, out int y) &&
            int.TryParse(cleaned[4..6], NumberStyles.Integer, CultureInfo.InvariantCulture, out int m) &&
            int.TryParse(cleaned[6..8], NumberStyles.Integer, CultureInfo.InvariantCulture, out int d))
        {
            try
            {
                date = new DateOnly(y, m, d);
            }
            catch (ArgumentOutOfRangeException)
            {
                return null;
            }
        }
        else
        {
            return null;
        }

        int currentYear = (nowLocal ?? DateTimeOffset.Now).Year;
        return date.Year != currentYear
            ? $"{date.Year}年{date.Month}月{date.Day}日"
            : $"{date.Month}月{date.Day}日";
    }

    private static string MapWeekdayShortChar(string code) => code.ToUpperInvariant() switch
    {
        "MO" => "一",
        "TU" => "二",
        "WE" => "三",
        "TH" => "四",
        "FR" => "五",
        "SA" => "六",
        "SU" => "日",
        _ => code
    };
}
