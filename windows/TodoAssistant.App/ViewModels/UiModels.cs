using System.Globalization;
using CommunityToolkit.Mvvm.ComponentModel;
using Microsoft.UI;
using Microsoft.UI.Xaml.Media;
using TodoAssistant.Core.Models;
using Windows.UI;

namespace TodoAssistant.App.ViewModels;

public sealed class TagBadgeItem
{
    public string Id { get; init; } = string.Empty;
    public string Name { get; init; } = string.Empty;
    public string ColorHex { get; init; } = "#2563EB";
    public SolidColorBrush BackgroundBrush { get; init; } = new(Color.FromArgb(36, 37, 99, 235));
    public SolidColorBrush ForegroundBrush { get; init; } = new(Color.FromArgb(255, 37, 99, 235));

    public static TagBadgeItem FromTag(TagItem tag)
    {
        Color c = ParseColorOrDefault(tag.ColorHex);
        return new TagBadgeItem
        {
            Id = tag.Id,
            Name = tag.Name,
            ColorHex = tag.ColorHex,
            BackgroundBrush = new SolidColorBrush(Color.FromArgb(34, c.R, c.G, c.B)),
            ForegroundBrush = new SolidColorBrush(c)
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

        return Color.FromArgb(255, 37, 99, 235);
    }
}

public sealed record SubtaskRowItem(string TaskId, string SubtaskId, string Title, bool Done);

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

    public bool IsCompleted => Occurrence.State is OccurrenceState.Done or OccurrenceState.Skipped;
    public bool IsDone => Occurrence.State == OccurrenceState.Done;
    public bool IsSkipped => Occurrence.State == OccurrenceState.Skipped;
    public bool IsMissed => Occurrence.State == OccurrenceState.Missed;
    public bool IsFired => Occurrence.State == OccurrenceState.Fired;
    public bool IsSnoozed => Occurrence.State == OccurrenceState.Snoozed;

    public string TriggerBadgeText => Task.TriggerType.ToDisplayName();
    public string TimeSummaryText { get; }
    public string AckBadgeText => Task.AckMode == AckMode.Notify ? string.Empty : Task.AckMode.ToDisplayName();
    public bool HasAckBadge => Task.AckMode != AckMode.Notify;

    public string StatusBadgeText { get; }
    public bool HasStatusBadge => !string.IsNullOrEmpty(StatusBadgeText);

    public IReadOnlyList<SubtaskItem> Subtasks { get; }
    public IReadOnlyList<SubtaskRowItem> SubtaskRows { get; }
    public bool HasSubtasks => Subtasks.Count > 0;
    public string SubtaskProgressText => HasSubtasks
        ? $"子任务 {Subtasks.Count(s => s.Done)}/{Subtasks.Count}"
        : string.Empty;

    public IReadOnlyList<TagBadgeItem> TagBadges { get; }
    public bool HasTags => TagBadges.Count > 0;

    public OccurrenceDisplayItem(OccurrenceWithTask source)
    {
        Source = source;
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
            return "收件箱 · 无定时";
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
                    : scheduledLocal.ToString("MM-dd");

        string baseText = $"{datePrefix} {scheduledLocal:HH:mm}";

        if (occ.State == OccurrenceState.Snoozed && occ.SnoozeUntilMs.HasValue)
        {
            DateTimeOffset snoozeLocal = DateTimeOffset.FromUnixTimeMilliseconds(occ.SnoozeUntilMs.Value).ToLocalTime();
            return $"{baseText} · 已推迟至 {snoozeLocal:MM-dd HH:mm}";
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
    public string AckBadgeText => Source.Task.AckMode.ToDisplayName();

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
        UpdateTick(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
    }

    public void UpdateTick(long nowMs)
    {
        long remainingMs = _targetMs - nowMs;
        if (remainingMs <= 0)
        {
            IsOverdue = true;
            long overdueSec = Math.Abs(remainingMs) / 1000;
            RemainingText = $"+{FormatSeconds(overdueSec)}";
            ProgressPercent = 100;
            StatusText = Source.Occurrence.NagCount > 0
                ? $"已到点 · 第 {Source.Occurrence.NagCount} 次提醒"
                : "计时已结束";
        }
        else
        {
            IsOverdue = false;
            long remSec = (remainingMs + 999) / 1000; // Ceil to whole second for crisp countdown display
            RemainingText = FormatSeconds(remSec);
            double elapsed = Math.Clamp(_totalDurationMs - remainingMs, 0, _totalDurationMs);
            ProgressPercent = _totalDurationMs > 0 ? Math.Clamp(elapsed * 100.0 / _totalDurationMs, 0, 100) : 0;
            StatusText = Source.Occurrence.State == OccurrenceState.Snoozed ? "已推迟" : "倒计时中";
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

    public string TriggerBadgeText => Task.TriggerType.ToDisplayName();
    public string ScheduleSummaryText { get; }
    public string NextOccurrenceText { get; }
    public bool HasNextOccurrence => !string.IsNullOrEmpty(NextOccurrenceText);

    public string AckBadgeText => Task.AckMode == AckMode.Notify ? string.Empty : Task.AckMode.ToDisplayName();
    public bool HasAckBadge => Task.AckMode != AckMode.Notify;

    public string SubtaskProgressText { get; }
    public bool HasSubtasks => !string.IsNullOrEmpty(SubtaskProgressText);

    public IReadOnlyList<TagBadgeItem> TagBadges { get; }
    public bool HasTags => TagBadges.Count > 0;

    public TaskListDisplayItem(TaskWithTags source)
    {
        Source = source;
        TagBadges = source.Tags.Select(TagBadgeItem.FromTag).ToArray();
        ScheduleSummaryText = TaskSummaryFormatter.FormatScheduleSummary(source.Task);

        if (source.NextActiveOccurrence?.ScheduledAtMs is long nextMs)
        {
            DateTimeOffset local = DateTimeOffset.FromUnixTimeMilliseconds(nextMs).ToLocalTime();
            NextOccurrenceText = $"下次：{local:yyyy-MM-dd HH:mm}";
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

            TriggerType.Timer => $"倒计时 {Math.Max(1, task.TimerMinutes ?? 1)} 分钟（手动开始）",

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

    private static string FormatLeadShort(int min)
    {
        if (min >= 1440 && min % 1440 == 0) return $"{min / 1440}天";
        if (min >= 60 && min % 60 == 0) return $"{min / 60}小时";
        return $"{min}分";
    }

    private static string FormatLunarSummary(TaskItem task)
    {
        int m = Math.Clamp(task.LunarMonth ?? 1, 1, 12);
        int d = Math.Clamp(task.LunarDay ?? 1, 1, 30);
        string leap = task.LunarIsLeap ? "闰" : string.Empty;
        return $"每年农历 {leap}{LunarMonths[m]}{LunarDays[d]} · {FormatTimeOfDay(task.TimeOfDayMinutes)}";
    }

    private static string FormatRRuleSummary(string rrule)
    {
        string upper = rrule.ToUpperInvariant();
        if (upper.Contains("FREQ=DAILY")) return "每天重复";
        if (upper.Contains("FREQ=WEEKLY"))
        {
            string intervalPart = upper.Contains("INTERVAL=2") ? "每两周" : "每周";
            int byDayIdx = upper.IndexOf("BYDAY=", StringComparison.Ordinal);
            if (byDayIdx >= 0)
            {
                string rest = upper[(byDayIdx + 6)..];
                int semi = rest.IndexOf(';');
                string days = semi >= 0 ? rest[..semi] : rest;
                string zh = string.Join("、", days.Split(',', StringSplitOptions.RemoveEmptyEntries).Select(MapWeekday));
                return $"{intervalPart} {zh}";
            }
            return intervalPart;
        }
        if (upper.Contains("FREQ=MONTHLY"))
        {
            if (upper.Contains("BYMONTHDAY=-1")) return "每月最后一天";
            return "每月重复";
        }
        if (upper.Contains("FREQ=YEARLY")) return "每年重复";
        return rrule;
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
