using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Core.Ai;

public static partial class OfflineNaturalLanguageParser
{

    // =========================================================================
    // Text Cleanup & Summary Formatting
    // =========================================================================

    private static string NormalizeWhitespace(string? input)
    {
        if (string.IsNullOrWhiteSpace(input))
        {
            return string.Empty;
        }

        return MultiWhitespaceRegex().Replace(input.Trim(), " ");
    }

    private static string RemoveSpan(string text, int index, int length)
    {
        if (index < 0 || length <= 0 || index + length > text.Length)
        {
            return text;
        }

        return string.Concat(text.AsSpan(0, index), " ", text.AsSpan(index + length));
    }

    private static string CleanupTitle(string raw)
    {
        string s = raw.Trim();
        s = TrimEdgePunctuation(s);

        // Iteratively remove leading filler words per spec §4.3.6
        for (int i = 0; i < 4; i++)
        {
            Match m = LeadingTitleFillerRegex().Match(s);
            if (!m.Success)
            {
                break;
            }

            string candidate = TrimEdgePunctuation(s[m.Length..]);
            if (string.IsNullOrEmpty(candidate))
            {
                break;
            }

            s = candidate;
        }

        s = MultiWhitespaceRegex().Replace(s, " ").Trim();
        return TrimEdgePunctuation(s);
    }

    private static string CleanSnoozeTitleHint(string raw)
    {
        string s = TrimEdgePunctuation(raw);
        s = LeadingBaRegex().Replace(s, string.Empty).Trim();
        s = SnoozeLeadingTimeModifierRegex().Replace(s, string.Empty).Trim();
        s = s.TrimEnd('的').Trim();
        s = CleanActionObjectPrefix(s, stripTrailingFiller: false);
        return TrimEdgePunctuation(s);
    }

    private static string CleanActionObjectPrefix(string raw, bool stripTrailingFiller)
    {
        string s = TrimEdgePunctuation(raw);
        s = LeadingObjectPrefixRegex().Replace(s, string.Empty);
        if (stripTrailingFiller)
        {
            s = s.TrimEnd('了', '吧');
        }

        return TrimEdgePunctuation(s);
    }

    private static string CleanTargetHint(string raw)
    {
        string s = TrimEdgePunctuation(raw);
        s = SearchSuffixStripRegex().Replace(s, string.Empty);
        return TrimEdgePunctuation(s);
    }

    private static string TrimEdgePunctuation(string s)
    {
        return s.Trim(' ', '\t', '\r', '\n', ',', '，', '.', '。', ';', '；', ':', '：', '!', '！', '?', '？', '、', '"', '\'', '“', '”', '「', '」', '《', '》');
    }

    private static string FormatIso(long utcMs, TimeZoneInfo tz) =>
        TimeZoneHelper.UtcMsToZoned(utcMs, tz).ToString("yyyy-MM-ddTHH:mm:sszzz", CultureInfo.InvariantCulture);

    public static string BuildSummary(AiOperation op)
    {
        return op.Kind switch
        {
            AiOperationKind.CreateTask => BuildCreateSummary(op),
            AiOperationKind.UpdateTask =>
                $"修改待办「{op.TaskTitleHint ?? op.TaskId}」" +
                (!string.IsNullOrWhiteSpace(op.NewTitle) ? $" → 「{op.NewTitle}」" : string.Empty),
            AiOperationKind.CompleteOccurrence =>
                $"{(op.Action == "skip" ? "跳过" : "完成")}待办「{op.TaskTitleHint ?? op.OccurrenceId ?? op.TaskId}」",
            AiOperationKind.SnoozeOccurrence => BuildSnoozeSummary(op),
            AiOperationKind.StartTimer =>
                op.TimerMinutes.HasValue
                    ? $"启动计时「{op.TaskTitleHint ?? op.TaskId}」（{op.TimerMinutes.Value} 分钟）"
                    : $"启动计时「{op.TaskTitleHint ?? op.TaskId}」",
            AiOperationKind.DeleteTask =>
                $"删除待办「{op.TaskTitleHint ?? op.TaskId}」",
            AiOperationKind.QueryTasks => BuildQuerySummary(op),
            _ => op.Kind.ToDisplayBadge()
        };
    }

    private static string BuildCreateSummary(AiOperation op)
    {
        var sb = new StringBuilder();
        sb.Append($"新建待办「{op.Title}」");
        var parts = new List<string>();
        if (op.TriggerType.HasValue)
        {
            parts.Add(op.TriggerType.Value.ToDisplayName());
        }
        if (!string.IsNullOrWhiteSpace(op.DueAtIso) &&
            DateTimeOffset.TryParse(op.DueAtIso, CultureInfo.InvariantCulture, DateTimeStyles.None, out DateTimeOffset due))
        {
            parts.Add(due.ToString("MM-dd HH:mm", CultureInfo.InvariantCulture));
        }
        else if (op.TriggerType == TriggerType.Interval && op.IntervalDays.HasValue)
        {
            parts.Add($"间隔 {op.IntervalDays.Value} 天");
        }
        else if (op.TriggerType == TriggerType.Lunar && op.LunarMonth.HasValue && op.LunarDay.HasValue)
        {
            parts.Add($"农历{(op.LunarIsLeap == true ? "闰" : string.Empty)}{op.LunarMonth}月{op.LunarDay}日");
        }
        else if (op.TriggerType == TriggerType.Timer && op.TimerMinutes.HasValue)
        {
            parts.Add($"{op.TimerMinutes.Value} 分钟");
        }

        if (op.AckMode.HasValue && op.AckMode.Value != AckMode.Notify)
        {
            parts.Add(op.AckMode.Value.ToDisplayName());
        }

        if (parts.Count > 0)
        {
            sb.Append($"（{string.Join(" · ", parts)}）");
        }

        return sb.ToString();
    }

    private static string BuildSnoozeSummary(AiOperation op)
    {
        string target = op.TaskTitleHint ?? op.OccurrenceId ?? op.TaskId ?? "待办";
        string delay = op.SnoozeMinutes.HasValue
            ? $"{op.SnoozeMinutes.Value} 分钟"
            : op.Preset switch
            {
                "10m" => "10 分钟",
                "1h" => "1 小时",
                "tonight" => "今晚",
                "tomorrow_morning" => "明天早上",
                _ => op.SnoozeUntilIso ?? "稍后"
            };
        return $"推迟「{target}」至 {delay}";
    }

    private static string BuildQuerySummary(AiOperation op) => op.Scope switch
    {
        "today" => "查询今天的待办",
        "overdue" => "查询已逾期/错过的待办",
        "upcoming" => $"查询未来 {op.DaysAhead ?? 7} 天的待办",
        "timers" => "查询计时模板与进行中的倒计时",
        "search" => $"搜索包含「{op.Keyword}」的待办",
        _ => "查询全部活跃待办"
    };

    // =========================================================================
    // JSON Helpers for NormalizeToolCall
    // =========================================================================

    private static string? GetString(JsonElement obj, string name)
    {
        if (!obj.TryGetProperty(name, out JsonElement prop) || prop.ValueKind != JsonValueKind.String)
        {
            return null;
        }

        string? val = prop.GetString()?.Trim();
        return string.IsNullOrEmpty(val) ? null : val;
    }

    private static int? GetPositiveInt(JsonElement obj, string name)
    {
        if (!obj.TryGetProperty(name, out JsonElement prop))
        {
            return null;
        }

        if (prop.ValueKind == JsonValueKind.Number && prop.TryGetInt32(out int v) && v > 0)
        {
            return v;
        }

        if (prop.ValueKind == JsonValueKind.String &&
            int.TryParse(prop.GetString(), NumberStyles.Integer, CultureInfo.InvariantCulture, out int sv) &&
            sv > 0)
        {
            return sv;
        }

        return null;
    }

    private static int? GetClampedInt(JsonElement obj, string name, int min, int max)
    {
        int? val = GetPositiveInt(obj, name);
        return val.HasValue ? Math.Clamp(val.Value, min, max) : null;
    }

    private static int? GetClampedTimeOfDay(JsonElement obj, string name)
    {
        if (!obj.TryGetProperty(name, out JsonElement prop))
        {
            return null;
        }

        if (prop.ValueKind == JsonValueKind.Number && prop.TryGetInt32(out int v))
        {
            return Math.Clamp(v, 0, 1439);
        }

        return null;
    }

    private static bool? GetBool(JsonElement obj, string name)
    {
        if (!obj.TryGetProperty(name, out JsonElement prop))
        {
            return null;
        }

        return prop.ValueKind switch
        {
            JsonValueKind.True => true,
            JsonValueKind.False => false,
            _ => null
        };
    }

    private static IReadOnlyList<int>? GetLeadReminders(JsonElement obj, string name)
    {
        if (!obj.TryGetProperty(name, out JsonElement prop) || prop.ValueKind != JsonValueKind.Array)
        {
            return null;
        }

        var list = new List<int>();
        foreach (JsonElement item in prop.EnumerateArray())
        {
            if (item.ValueKind == JsonValueKind.Number && item.TryGetInt32(out int v) && v > 0)
            {
                list.Add(v);
            }
        }

        return list.Count == 0 ? null : list.Distinct().OrderDescending().ToArray();
    }

    private static IReadOnlyList<string>? GetStringList(JsonElement obj, string name)
    {
        if (!obj.TryGetProperty(name, out JsonElement prop) || prop.ValueKind != JsonValueKind.Array)
        {
            return null;
        }

        var list = new List<string>();
        foreach (JsonElement item in prop.EnumerateArray())
        {
            if (item.ValueKind == JsonValueKind.String)
            {
                string? s = item.GetString()?.Trim();
                if (!string.IsNullOrEmpty(s))
                {
                    list.Add(s);
                }
            }
        }

        return list.Count == 0 ? null : list.Distinct(StringComparer.Ordinal).ToArray();
    }

    private static string? StripRRulePrefix(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw))
        {
            return null;
        }

        string trimmed = raw.Trim();
        if (trimmed.StartsWith("RRULE:", StringComparison.OrdinalIgnoreCase))
        {
            trimmed = trimmed["RRULE:".Length..].Trim();
        }

        return string.IsNullOrEmpty(trimmed) ? null : trimmed;
    }

    private static TriggerType ParseTriggerTypeOrInfer(
        string? wire,
        string? dueAtIso,
        string? rrule,
        int? intervalDays,
        int? timerMinutes,
        int? lunarMonth,
        IReadOnlyList<int>? leadReminders)
    {
        if (!string.IsNullOrWhiteSpace(wire))
        {
            switch (wire.Trim().ToLowerInvariant())
            {
                case "once": return TriggerType.Once;
                case "rrule": return TriggerType.RRule;
                case "interval": return TriggerType.Interval;
                case "timer": return TriggerType.Timer;
                case "deadline": return TriggerType.Deadline;
                case "lunar": return TriggerType.Lunar;
                case "workday": return TriggerType.Workday;
                case "inbox": return TriggerType.Inbox;
            }
        }

        if (!string.IsNullOrWhiteSpace(rrule)) return TriggerType.RRule;
        if (lunarMonth.HasValue) return TriggerType.Lunar;
        if (intervalDays.HasValue) return TriggerType.Interval;
        if (timerMinutes.HasValue) return TriggerType.Timer;
        if (leadReminders is not null && leadReminders.Count > 0) return TriggerType.Deadline;
        if (!string.IsNullOrWhiteSpace(dueAtIso)) return TriggerType.Once;
        return TriggerType.Inbox;
    }

    private static AckMode ParseAckModeSafe(string? wire, AckMode fallback) =>
        EnumWireExtensions.TryParseAckMode(wire, out AckMode mode) ? mode : fallback;

    private static AckMode? TryParseAckModeNullable(string? wire) =>
        EnumWireExtensions.TryParseAckMode(wire, out AckMode mode) ? mode : null;

    private static CalendarMode ParseCalendarModeSafe(string? wire, CalendarMode fallback) =>
        EnumWireExtensions.TryParseCalendarMode(wire, out CalendarMode mode) ? mode : fallback;

    private static CalendarMode? TryParseCalendarModeNullable(string? wire) =>
        EnumWireExtensions.TryParseCalendarMode(wire, out CalendarMode mode) ? mode : null;

    private static string? NormalizeSnoozePreset(string? preset) => preset?.Trim().ToLowerInvariant() switch
    {
        "10m" => "10m",
        "1h" => "1h",
        "tonight" => "tonight",
        "tomorrow_morning" => "tomorrow_morning",
        _ => null
    };

    private static string NormalizeQueryScope(string? scope) => scope?.Trim().ToLowerInvariant() switch
    {
        "today" => "today",
        "overdue" => "overdue",
        "upcoming" => "upcoming",
        "timers" => "timers",
        "search" => "search",
        "all" => "all",
        _ => "all"
    };
}
