using System.Globalization;
using CommunityToolkit.Mvvm.ComponentModel;
using Microsoft.UI.Xaml.Media;
using TodoAssistant.Core.Models;
using Windows.UI;
using Windows.UI.Text;

namespace TodoAssistant.App.ViewModels;

public sealed class TagBadgeItem
{
    public static readonly string[] Palette =
    [
        "#007AFF", // Blue
        "#5856D6", // Indigo
        "#34C759", // Green
        "#FF9500", // Orange
        "#FF3B30", // Red
        "#06B6D4", // Cyan
        "#EC4899", // Pink
        "#8E8E93"  // Gray
    ];

    public string Id { get; init; } = string.Empty;
    public string Name { get; init; } = string.Empty;
    public string ColorHex { get; init; } = "#007AFF";
    public SolidColorBrush DotBrush { get; init; } = new(Color.FromArgb(255, 0, 122, 255));
    public SolidColorBrush TintBrush { get; init; } = new(Color.FromArgb(40, 0, 122, 255));

    public static TagBadgeItem FromTag(TagItem tag)
    {
        Color c = ParseColorOrDefault(tag.ColorHex);
        return new TagBadgeItem
        {
            Id = tag.Id,
            Name = tag.Name,
            ColorHex = tag.ColorHex,
            DotBrush = new SolidColorBrush(c),
            TintBrush = new SolidColorBrush(Color.FromArgb(40, c.R, c.G, c.B))
        };
    }

    public static Color ParseColorOrDefault(string? hex)
    {
        if (!string.IsNullOrWhiteSpace(hex))
        {
            string s = hex.Trim().TrimStart('#');
            if (s.Length == 6 &&
                byte.TryParse(s[0..2], NumberStyles.HexNumber, CultureInfo.InvariantCulture, out byte r) &&
                byte.TryParse(s[2..4], NumberStyles.HexNumber, CultureInfo.InvariantCulture, out byte g) &&
                byte.TryParse(s[4..6], NumberStyles.HexNumber, CultureInfo.InvariantCulture, out byte b))
            {
                return Color.FromArgb(255, r, g, b);
            }
        }

        return Color.FromArgb(255, 0, 122, 255);
    }
}

public sealed record SubtaskRowItem(string TaskId, string SubtaskId, string Title, bool Done)
{
    public TextDecorations TitleDecorations => Done ? TextDecorations.Strikethrough : TextDecorations.None;
    public double TitleOpacity => Done ? 0.52 : 1.0;
}

public sealed class OccurrenceDisplayItem
{
    public OccurrenceWithTask Source { get; }
    public Occurrence Occurrence => Source.Occurrence;
    public TaskItem Task => Source.Task;

    public string OccurrenceId => Occurrence.Id;
    public string TaskId => Task.Id;
    public string Title => Task.Title;
    public string Notes => Task.Notes;
    public bool HasNotes => !string.IsNullOrWhiteSpace(Task.Notes);

    public bool IsOverdueItem { get; }
    public bool IsInbox => Task.TriggerType == TriggerType.Inbox;
    public bool IsCompleted => Occurrence.State is OccurrenceState.Done or OccurrenceState.Skipped;
    public bool IsDone => Occurrence.State == OccurrenceState.Done;
    public bool IsSkipped => Occurrence.State == OccurrenceState.Skipped;
    public bool IsMissed => Occurrence.State == OccurrenceState.Missed;
    public bool IsFired => Occurrence.State == OccurrenceState.Fired;
    public bool IsSnoozed => Occurrence.State == OccurrenceState.Snoozed;
    public bool ShowSnoozeAction => !IsInbox && !IsCompleted;

    // Noise reduction: hide "一次性" and "收件箱" badges when redundant.
    public string TriggerBadgeText => Task.TriggerType.ToDisplayName();
    public bool ShowTriggerBadge => Task.TriggerType != TriggerType.Once && Task.TriggerType != TriggerType.Inbox;

    public string TimeSummaryText { get; }
    public string AckBadgeText => Task.AckMode == AckMode.Notify ? string.Empty : Task.AckMode.ToDisplayName();
    public bool HasAckBadge => Task.AckMode != AckMode.Notify;
    public string AckTone => Task.AckMode == AckMode.Alarm ? "Danger" : Task.AckMode == AckMode.Confirm ? "Warning" : "Neutral";

    public string StatusBadgeText { get; }
    public bool HasStatusBadge => !string.IsNullOrEmpty(StatusBadgeText);
    public string StatusTone => IsOverdueItem || IsMissed ? "Danger" : (IsSnoozed || IsFired ? "Warning" : "Neutral");

    public string CheckRingTone =>
        IsOverdueItem || IsMissed
            ? "Danger"
            : Task.AckMode == AckMode.Alarm
                ? "Warning"
                : "Accent";

    public IReadOnlyList<SubtaskItem> Subtasks { get; }
    public IReadOnlyList<SubtaskRowItem> SubtaskRows { get; }
    public bool HasSubtasks => Subtasks.Count > 0;
    public string SubtaskProgressText => HasSubtasks
        ? $"{Subtasks.Count(s => s.Done)}/{Subtasks.Count}"
        : string.Empty;

    public IReadOnlyList<TagBadgeItem> TagBadges { get; }
    public bool HasTags => TagBadges.Count > 0;

    public OccurrenceDisplayItem(OccurrenceWithTask source, bool isOverdue = false)
    {
        Source = source;
        IsOverdueItem = isOverdue;
        Subtasks = source.Task.GetSubtasks();
        SubtaskRows = Subtasks.Select(s => new SubtaskRowItem(source.Task.Id, s.Id, s.Title, s.Done)).ToArray();
        TagBadges = source.Tags.Select(TagBadgeItem.FromTag).ToArray();
        TimeSummaryText = BuildTimeSummary(source.Occurrence, source.Task);
        StatusBadgeText = BuildStatusBadge(source.Occurrence, source.Task);
    }

    private static string BuildTimeSummary(Occurrence occ, TaskItem task)
    {
        if (task.TriggerType == TriggerType.Inbox || !occ.ScheduledAtMs.HasValue)
        {
            return "未设提醒时间";
        }

        DateTimeOffset scheduledLocal = DateTimeOffset.FromUnixTimeMilliseconds(occ.ScheduledAtMs.Value).ToLocalTime();
        DateOnly today = DateOnly.FromDateTime(DateTimeOffset.Now.DateTime);
        DateOnly schedDate = DateOnly.FromDateTime(scheduledLocal.DateTime);

        string datePrefix = schedDate == today
            ? "今天"
            : schedDate == today.AddDays(-1)
                ? "昨天"
                : schedDate == today.AddDays(1)
                    ? "明天"
                    : scheduledLocal.ToString("M月d日");

        string baseText = $"{datePrefix} {scheduledLocal:HH:mm}";

        if (occ.State == OccurrenceState.Snoozed && occ.SnoozeUntilMs.HasValue)
        {
            DateTimeOffset snoozeLocal = DateTimeOffset.FromUnixTimeMilliseconds(occ.SnoozeUntilMs.Value).ToLocalTime();
            return $"{baseText} · 推迟至 {snoozeLocal:MM-dd HH:mm}";
        }

        if (occ.State == OccurrenceState.Done && occ.CompletedAtMs.HasValue)
        {
            DateTimeOffset doneLocal = DateTimeOffset.FromUnixTimeMilliseconds(occ.CompletedAtMs.Value).ToLocalTime();
            return $"完成于 {doneLocal:HH:mm}";
        }

        if (occ.State == OccurrenceState.Skipped)
        {
            return $"{baseText} · 已跳过";
        }

        return baseText;
    }

    private static string BuildStatusBadge(Occurrence occ, TaskItem task)
    {
        if (occ.State == OccurrenceState.Missed)
        {
            return "已错过";
        }

        if (occ.State == OccurrenceState.Snoozed)
        {
            return "已推迟";
        }

        if (occ.State == OccurrenceState.Fired && task.AckMode is AckMode.Confirm or AckMode.Alarm)
        {
            NagPolicy policy = task.GetNagPolicy();
            return policy.MaxCount > 0
                ? $"第 {occ.NagCount}/{policy.MaxCount} 次提醒"
                : $"第 {occ.NagCount} 次提醒";
        }

        if (occ.State == OccurrenceState.Fired)
        {
            return "已提醒";
        }

        return string.Empty;
    }
}

public sealed partial class ActiveTimerDisplayItem : ObservableObject
{
    private readonly long _targetMs;
    private readonly long _totalDurationMs;

    public OccurrenceWithTask Source { get; }
    public string OccurrenceId => Source.Occurrence.Id;
    public string TaskId => Source.Task.Id;
    public string Title => Source.Task.Title;
    public int DurationMinutes => Math.Max(1, Source.Task.TimerMinutes ?? 1);
    public string DurationBadgeText => $"{DurationMinutes} 分钟";
    public string AckBadgeText => Source.Task.AckMode.ToDisplayName();
    public bool HasAckBadge => Source.Task.AckMode != AckMode.Notify;
    public string AckTone => Source.Task.AckMode == AckMode.Alarm ? "Danger" : "Warning";

    [ObservableProperty]
    public partial string RemainingText { get; set; }

    [ObservableProperty]
    public partial double ProgressPercent { get; set; }

    [ObservableProperty]
    public partial string TargetTimeText { get; set; }

    [ObservableProperty]
    public partial bool IsOverdue { get; set; }

    [ObservableProperty]
    public partial string StatusText { get; set; }

    [ObservableProperty]
    public partial string StatusTone { get; set; }

    public ActiveTimerDisplayItem(OccurrenceWithTask source)
    {
        Source = source;
        _targetMs = source.Occurrence.State == OccurrenceState.Snoozed && source.Occurrence.SnoozeUntilMs.HasValue
            ? source.Occurrence.SnoozeUntilMs.Value
            : source.Occurrence.ScheduledAtMs ?? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        _totalDurationMs = Math.Max(1, source.Task.TimerMinutes ?? 1) * 60_000L;

        DateTimeOffset targetLocal = DateTimeOffset.FromUnixTimeMilliseconds(_targetMs).ToLocalTime();
        TargetTimeText = source.Occurrence.State == OccurrenceState.Snoozed
            ? $"推迟至 {targetLocal:HH:mm:ss}"
            : $"预计 {targetLocal:HH:mm:ss} 结束";

        RemainingText = "00:00";
        StatusText = string.Empty;
        StatusTone = "Warning";
        UpdateTick(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
    }

    public void UpdateTick(long nowMs)
    {
        long remainingMs = _targetMs - nowMs;
        if (remainingMs <= 0)
        {
            IsOverdue = true;
            StatusTone = "Danger";
            long overdueSec = Math.Abs(remainingMs) / 1000;
            RemainingText = $"+{FormatSeconds(overdueSec)}";
            ProgressPercent = 100;
            StatusText = Source.Occurrence.NagCount > 0
                ? $"已到点 · 第 {Source.Occurrence.NagCount} 次提醒"
                : "计时已超时";
        }
        else
        {
            IsOverdue = false;
            StatusTone = "Warning";
            long remSec = (remainingMs + 999) / 1000;
            RemainingText = FormatSeconds(remSec);
            // Display remaining countdown fraction (100% -> 3%) like iOS Clock so the ring is rich from the start.
            long effectiveTotalMs = Math.Max(_totalDurationMs, remainingMs);
            ProgressPercent = effectiveTotalMs > 0
                ? Math.Clamp(remainingMs * 100.0 / effectiveTotalMs, 3.0, 100.0)
                : 100.0;
            StatusText = Source.Occurrence.State == OccurrenceState.Snoozed ? "已延长" : "倒计时中";
        }
    }

    private static string FormatSeconds(long totalSeconds)
    {
        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        return hours > 0
            ? $"{hours:D2}:{minutes:D2}:{seconds:D2}"
            : $"{minutes:D2}:{seconds:D2}";
    }
}

public sealed class TaskListDisplayItem
{
    public TaskWithTags Source { get; }
    public TaskItem Task => Source.Task;
    public string TaskId => Task.Id;
    public string Title => Task.Title;
    public string Notes => Task.Notes;
    public bool HasNotes => !string.IsNullOrWhiteSpace(Task.Notes);
    public bool IsArchived => Task.Archived;
    public bool IsTimer => Task.TriggerType == TriggerType.Timer;
    public bool CanStartTimer => IsTimer && !IsArchived;
    public bool IsRunningTimer { get; }

    public string ArchiveActionLabel => IsArchived ? "恢复" : "归档";
    public double CardOpacity => IsArchived ? 0.62 : 1.0;

    public string TriggerBadgeText => Task.TriggerType.ToDisplayName();
    public bool ShowTriggerBadge => Task.TriggerType != TriggerType.Once;
    public string DurationBadgeText => Task.TimerMinutes.HasValue ? $"{Math.Max(1, Task.TimerMinutes.Value)} 分钟" : string.Empty;

    public string ScheduleSummaryText { get; }
    public string NextOccurrenceText { get; }
    public bool HasNextOccurrence => !string.IsNullOrEmpty(NextOccurrenceText);

    public string AckBadgeText => Task.AckMode == AckMode.Notify ? string.Empty : Task.AckMode.ToDisplayName();
    public bool HasAckBadge => Task.AckMode != AckMode.Notify;
    public string AckTone => Task.AckMode == AckMode.Alarm ? "Danger" : Task.AckMode == AckMode.Confirm ? "Warning" : "Neutral";

    public string SubtaskProgressText { get; }
    public bool HasSubtasks => !string.IsNullOrEmpty(SubtaskProgressText);

    public IReadOnlyList<TagBadgeItem> TagBadges { get; }
    public bool HasTags => TagBadges.Count > 0;

    public TaskListDisplayItem(TaskWithTags source, bool isRunningTimer = false)
    {
        Source = source;
        IsRunningTimer = isRunningTimer;
        TagBadges = source.Tags.Select(TagBadgeItem.FromTag).ToArray();
        ScheduleSummaryText = TaskSummaryFormatter.FormatScheduleSummary(source.Task);

        if (source.NextActiveOccurrence?.ScheduledAtMs is long nextMs)
        {
            DateTimeOffset local = DateTimeOffset.FromUnixTimeMilliseconds(nextMs).ToLocalTime();
            NextOccurrenceText = $"下次 {local:M月d日 HH:mm}";
        }
        else
        {
            NextOccurrenceText = string.Empty;
        }

        IReadOnlyList<SubtaskItem> subtasks = source.Task.GetSubtasks();
        SubtaskProgressText = subtasks.Count > 0
            ? $"子任务 {subtasks.Count(s => s.Done)}/{subtasks.Count}"
            : string.Empty;
    }
}

public static class TaskSummaryFormatter
{
    private static readonly string[] LunarMonths =
        ["", "正月", "二月", "三月", "四月", "五月", "六月", "七月", "八月", "九月", "十月", "冬月", "腊月"];

    private static readonly string[] LunarDays =
    [
        "", "初一", "初二", "初三", "初四", "初五", "初六", "初七", "初八", "初九", "初十",
        "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十",
        "廿一", "廿二", "廿三", "廿四", "廿五", "廿六", "廿七", "廿八", "廿九", "三十"
    ];

    public static string FormatTimeOfDay(int? minutes)
    {
        int m = Math.Clamp(minutes ?? 540, 0, 1439);
        return $"{m / 60:D2}:{m % 60:D2}";
    }

    public static string FormatScheduleSummary(TaskItem task)
    {
        return task.TriggerType switch
        {
            TriggerType.Once => task.DueAtMs.HasValue
                ? DateTimeOffset.FromUnixTimeMilliseconds(task.DueAtMs.Value).ToLocalTime().ToString("yyyy-MM-dd HH:mm")
                : "未设置时间",

            TriggerType.RRule => string.IsNullOrWhiteSpace(task.RRule)
                ? "固定周期"
                : $"{FormatRRuleSummary(task.RRule)} · {FormatDueTime(task.DueAtMs)}",

            TriggerType.Interval => $"完成后每隔 {Math.Max(1, task.IntervalDays ?? 1)} 天 · {FormatTimeOfDay(task.TimeOfDayMinutes)}",

            TriggerType.Timer => $"倒计时 {Math.Max(1, task.TimerMinutes ?? 1)} 分钟",

            TriggerType.Deadline => FormatDeadlineSummary(task),

            TriggerType.Lunar => FormatLunarSummary(task),

            TriggerType.Workday => $"中国法定工作日（含调休）· {FormatTimeOfDay(task.TimeOfDayMinutes)}",

            TriggerType.Inbox => "收件箱 · 无定时",

            _ => task.TriggerType.ToDisplayName()
        };
    }

    private static string FormatDueTime(long? dueAtMs) =>
        dueAtMs.HasValue
            ? DateTimeOffset.FromUnixTimeMilliseconds(dueAtMs.Value).ToLocalTime().ToString("HH:mm")
            : "09:00";

    private static string FormatDeadlineSummary(TaskItem task)
    {
        string due = task.DueAtMs.HasValue
            ? DateTimeOffset.FromUnixTimeMilliseconds(task.DueAtMs.Value).ToLocalTime().ToString("yyyy-MM-dd HH:mm")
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
        if (min >= 1440 && min % 1440 == 0) return $"{min / 1440}天";
        if (min >= 60 && min % 60 == 0) return $"{min / 60}小时";
        return $"{min}分钟";
    }

    private static string FormatLunarSummary(TaskItem task)
    {
        int m = Math.Clamp(task.LunarMonth ?? 1, 1, 12);
        int d = Math.Clamp(task.LunarDay ?? 1, 1, 30);
        string leap = task.LunarIsLeap ? "闰" : string.Empty;
        return $"每年农历 {leap}{LunarMonths[m]}{LunarDays[d]} · {FormatTimeOfDay(task.TimeOfDayMinutes)}";
    }

    public static string FormatRRuleSummary(string? rrule)
    {
        if (string.IsNullOrWhiteSpace(rrule))
        {
            return "未设置周期";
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
            if (eq > 0)
            {
                parts[kv[..eq]] = kv[(eq + 1)..];
            }
        }

        int interval = parts.TryGetValue("INTERVAL", out string? intStr) && int.TryParse(intStr, out int iv) && iv > 1
            ? iv
            : 1;
        int count = parts.TryGetValue("COUNT", out string? cntStr) && int.TryParse(cntStr, out int c) && c > 0
            ? c
            : 0;

        string freq = parts.GetValueOrDefault("FREQ", string.Empty);
        string core = freq switch
        {
            "DAILY" => interval == 1 ? "每天" : $"每 {interval} 天",
            "WEEKLY" => FormatWeeklyPart(interval, parts.GetValueOrDefault("BYDAY")),
            "MONTHLY" => FormatMonthlyPart(interval, parts.GetValueOrDefault("BYMONTHDAY"), parts.GetValueOrDefault("BYDAY")),
            "YEARLY" => interval == 1 ? "每年" : $"每 {interval} 年",
            _ => "自定义周期规则"
        };

        if (count > 0)
        {
            core += $" · 共 {count} 次";
        }

        return core;
    }

    private static string FormatWeeklyPart(int interval, string? byDay)
    {
        string prefix = interval == 1 ? "每周" : interval == 2 ? "每两周" : $"每 {interval} 周";
        if (string.IsNullOrWhiteSpace(byDay))
        {
            return prefix;
        }

        string[] tokens = byDay.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
        string zh = string.Join("、", tokens.Select(MapWeekday));
        return $"{prefix}{zh}";
    }

    private static string FormatMonthlyPart(int interval, string? byMonthDay, string? byDay)
    {
        string prefix = interval == 1 ? "每月" : $"每 {interval} 个月";
        if (!string.IsNullOrWhiteSpace(byMonthDay))
        {
            if (byMonthDay == "-1")
            {
                return $"{prefix}最后一天";
            }

            if (int.TryParse(byMonthDay, out int day) && day > 0)
            {
                return $"{prefix} {day} 日";
            }
        }

        if (!string.IsNullOrWhiteSpace(byDay))
        {
            return $"{prefix}按星期重复";
        }

        return prefix;
    }

    private static string MapWeekday(string code) => code switch
    {
        "MO" => "周一",
        "TU" => "周二",
        "WE" => "周三",
        "TH" => "周四",
        "FR" => "周五",
        "SA" => "周六",
        "SU" => "周日",
        _ => code
    };
}
