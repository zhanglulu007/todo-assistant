using System.Globalization;
using CommunityToolkit.Mvvm.ComponentModel;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Presentation;
using Windows.UI;
using Windows.UI.Text;

namespace TodoAssistant.App.ViewModels;

public sealed class TagBadgeItem
{
    public static string[] Palette => TagPalette.Colors;

    public string Id { get; init; } = string.Empty;
    public string Name { get; init; } = string.Empty;
    public string ColorHex { get; init; } = TagPalette.Colors[0];

    public static TagBadgeItem FromTag(TagItem tag) => new()
    {
        Id = tag.Id,
        Name = tag.Name,
        ColorHex = tag.ColorHex
    };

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
    public IReadOnlyList<string> AllOccurrenceIds { get; }
    public int MergedCount => AllOccurrenceIds.Count;
    public bool IsMergedRecurring => MergedCount > 1;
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
    public bool ShowScheduleInboxAction => IsInbox && !IsCompleted;

    // Noise reduction (U-05): hide "一次性" and "收件箱" badges when redundant.
    public string TriggerBadgeText => Task.TriggerType == TriggerType.RRule && !string.IsNullOrWhiteSpace(Task.RRule)
        ? TaskSummaryFormatter.FormatRRuleSummary(Task.RRule)
        : Task.TriggerType.ToDisplayName();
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

    public OccurrenceDisplayItem(
        OccurrenceWithTask source,
        bool isOverdue = false,
        IReadOnlyList<string>? mergedOccurrenceIds = null,
        DateTimeOffset? nowLocal = null)
    {
        Source = source;
        IsOverdueItem = isOverdue;
        AllOccurrenceIds = mergedOccurrenceIds is { Count: > 0 } ? mergedOccurrenceIds : [source.Occurrence.Id];
        Subtasks = source.Task.GetSubtasks();
        SubtaskRows = Subtasks.Select(s => new SubtaskRowItem(source.Task.Id, s.Id, s.Title, s.Done)).ToArray();
        TagBadges = source.Tags.Select(TagBadgeItem.FromTag).ToArray();
        TimeSummaryText = BuildTimeSummary(source.Occurrence, source.Task, isOverdue, nowLocal);
        StatusBadgeText = BuildStatusBadge(source.Occurrence, source.Task, AllOccurrenceIds.Count);
    }

    private static string BuildTimeSummary(Occurrence occ, TaskItem task, bool isOverdue, DateTimeOffset? nowLocal)
    {
        if (task.TriggerType == TriggerType.Inbox || !occ.ScheduledAtMs.HasValue)
        {
            return "未设提醒时间";
        }

        DateTimeOffset now = nowLocal ?? DateTimeOffset.Now;
        long nowMs = now.ToUnixTimeMilliseconds();

        if (occ.State == OccurrenceState.Done && occ.CompletedAtMs.HasValue)
        {
            return $"完成于 {RelativeTimeFormatter.FormatClockTime(occ.CompletedAtMs.Value)}";
        }

        if (occ.State == OccurrenceState.Skipped)
        {
            return $"{RelativeTimeFormatter.FormatRelativeDateTime(occ.ScheduledAtMs.Value, now)} · 已跳过";
        }

        if (occ.State == OccurrenceState.Snoozed && occ.SnoozeUntilMs.HasValue)
        {
            return $"{RelativeTimeFormatter.FormatRelativeDateTime(occ.SnoozeUntilMs.Value, now)}（已推迟）";
        }

        long effectiveMs = occ.SnoozeUntilMs ?? occ.ScheduledAtMs.Value;
        if (isOverdue && effectiveMs < nowMs)
        {
            return RelativeTimeFormatter.FormatOverdueDuration(effectiveMs, nowMs);
        }

        return RelativeTimeFormatter.FormatRelativeDateTime(effectiveMs, now);
    }

    private static string BuildStatusBadge(Occurrence occ, TaskItem task, int mergedCount)
    {
        if (mergedCount > 1)
        {
            return $"已错过 {mergedCount} 次";
        }

        if (occ.State == OccurrenceState.Missed)
        {
            return ActionCopyCatalog.MissedStateLabel;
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

        string targetClock = RelativeTimeFormatter.FormatClockTime(_targetMs);
        TargetTimeText = source.Occurrence.State == OccurrenceState.Snoozed
            ? $"延长至 {targetClock}"
            : $"预计 {targetClock} 结束";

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
            RemainingText = $"+{RelativeTimeFormatter.FormatTimerSeconds(overdueSec)}";
            ProgressPercent = 100;
            StatusText = Source.Occurrence.NagCount > 0
                ? $"已超时 · 第 {Source.Occurrence.NagCount} 次提醒"
                : "计时已超时";
        }
        else
        {
            IsOverdue = false;
            StatusTone = "Warning";
            long remSec = (remainingMs + 999) / 1000;
            RemainingText = RelativeTimeFormatter.FormatTimerSeconds(remSec);
            long effectiveTotalMs = Math.Max(_totalDurationMs, remainingMs);
            ProgressPercent = effectiveTotalMs > 0
                ? Math.Clamp(remainingMs * 100.0 / effectiveTotalMs, 3.0, 100.0)
                : 100.0;
            StatusText = Source.Occurrence.State == OccurrenceState.Snoozed ? "已延长" : "倒计时中";
        }
    }
}

public sealed class TaskListDisplayItem
{
    public TaskWithTags Source { get; }
    public TaskItem Task => Source.Task;
    public Occurrence? NextOccurrence => Source.NextActiveOccurrence;
    public string TaskId => Task.Id;
    public string Title => Task.Title;
    public string Notes => Task.Notes;
    public bool HasNotes => !string.IsNullOrWhiteSpace(Task.Notes);
    public bool IsArchived => Task.Archived;
    public bool IsInbox => Task.TriggerType == TriggerType.Inbox;
    public bool IsTimer => Task.TriggerType == TriggerType.Timer;
    public bool CanStartTimer => IsTimer && !IsArchived;
    public bool CanQuickCheck => !IsArchived && !IsTimer && NextOccurrence is not null;
    public bool IsRunningTimer { get; }
    public string RunningTimerLabel { get; }

    public string ArchiveActionLabel => IsArchived ? "恢复" : "归档";
    public double CardOpacity => IsArchived ? 0.62 : 1.0;

    public string TriggerBadgeText => Task.TriggerType == TriggerType.RRule && !string.IsNullOrWhiteSpace(Task.RRule)
        ? TaskSummaryFormatter.FormatRRuleSummary(Task.RRule)
        : Task.TriggerType.ToDisplayName();
    public bool ShowTriggerBadge => Task.TriggerType != TriggerType.Once;
    public string DurationBadgeText => Task.TimerMinutes.HasValue ? $"{Math.Max(1, Task.TimerMinutes.Value)} 分钟" : string.Empty;

    public string ScheduleSummaryText { get; }
    public string NextOccurrenceText { get; }
    public bool HasNextOccurrence => !string.IsNullOrEmpty(NextOccurrenceText);
    public bool IsNextOverdue { get; }

    public string AckBadgeText => Task.AckMode == AckMode.Notify ? string.Empty : Task.AckMode.ToDisplayName();
    public bool HasAckBadge => Task.AckMode != AckMode.Notify;
    public string AckTone => Task.AckMode == AckMode.Alarm ? "Danger" : Task.AckMode == AckMode.Confirm ? "Warning" : "Neutral";

    public string CheckRingTone => IsNextOverdue ? "Danger" : Task.AckMode == AckMode.Alarm ? "Warning" : "Accent";

    public string SubtaskProgressText { get; }
    public bool HasSubtasks => !string.IsNullOrEmpty(SubtaskProgressText);

    public IReadOnlyList<TagBadgeItem> TagBadges { get; }
    public bool HasTags => TagBadges.Count > 0;
    public string HighlightQuery { get; }
    public string Emoji { get; }
    public string? ExplicitEmoji { get; }
    public int SortOrder { get; }

    public TaskListDisplayItem(
        TaskWithTags source,
        bool isRunningTimer = false,
        string? runningRemainingText = null,
        DateTimeOffset? nowLocal = null,
        string? highlightQuery = null,
        string? emoji = null,
        string? explicitEmoji = null,
        int sortOrder = 0)
    {
        Source = source;
        HighlightQuery = highlightQuery ?? string.Empty;
        Emoji = string.IsNullOrWhiteSpace(emoji) ? TimerEmojiGuesser.Guess(source.Task.Title, explicitEmoji) : emoji;
        ExplicitEmoji = explicitEmoji;
        SortOrder = sortOrder;
        IsRunningTimer = isRunningTimer;
        RunningTimerLabel = isRunningTimer && !string.IsNullOrWhiteSpace(runningRemainingText)
            ? $"运行中 · {runningRemainingText}"
            : isRunningTimer ? "运行中" : "开始计时";
        TagBadges = source.Tags.Select(TagBadgeItem.FromTag).ToArray();
        ScheduleSummaryText = TaskSummaryFormatter.FormatScheduleSummary(source.Task, nowLocal);

        DateTimeOffset now = nowLocal ?? DateTimeOffset.Now;
        long nowMs = now.ToUnixTimeMilliseconds();

        // N-49: Next fire time MUST consider SnoozeUntilMs and label "(已推迟)" when snoozed.
        Occurrence? next = source.NextActiveOccurrence;
        if (next is not null)
        {
            bool snoozed = next.State == OccurrenceState.Snoozed && next.SnoozeUntilMs.HasValue;
            long? effectiveMs = snoozed ? next.SnoozeUntilMs : next.ScheduledAtMs;
            if (effectiveMs.HasValue)
            {
                IsNextOverdue = effectiveMs.Value < nowMs && next.State is OccurrenceState.Pending or OccurrenceState.Fired or OccurrenceState.Missed;
                string rel = RelativeTimeFormatter.FormatRelativeDateTime(effectiveMs.Value, now);
                NextOccurrenceText = snoozed ? $"{rel}（已推迟）" : rel;
            }
            else
            {
                NextOccurrenceText = string.Empty;
            }
        }
        else
        {
            NextOccurrenceText = string.Empty;
        }

        IReadOnlyList<SubtaskItem> subtasks = source.Task.GetSubtasks();
        SubtaskProgressText = subtasks.Count > 0
            ? $"{subtasks.Count(s => s.Done)}/{subtasks.Count}"
            : string.Empty;
    }
}
