using System.Globalization;
using CommunityToolkit.Mvvm.ComponentModel;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Presentation;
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
    public PresentationModel Presentation { get; }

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
    public string TimeSummaryTone => Presentation.Accent.ToToneString();
    public string AckBadgeText => Task.AckMode == AckMode.Notify ? string.Empty : Task.AckMode.ToDisplayName();
    public bool HasAckBadge => Task.AckMode != AckMode.Notify;
    public string AckTone => Task.AckMode == AckMode.Alarm ? "Danger" : Task.AckMode == AckMode.Confirm ? "Warning" : "Neutral";

    public string StatusBadgeText { get; }
    public bool HasStatusBadge => !string.IsNullOrEmpty(StatusBadgeText);
    public string StatusTone => IsMergedRecurring ? "Danger" : Presentation.Accent.ToToneString();

    // E-02a / V2-16: Unified cross-surface indicator ring color derived directly from ReminderPresentation.
    public string CheckRingTone => Presentation.IndicatorAccent.ToToneString();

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
        DateTimeOffset now = nowLocal ?? DateTimeOffset.Now;
        long nowMs = now.ToUnixTimeMilliseconds();
        string localTzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        Presentation = ReminderPresentation.Of(
            source.Occurrence,
            source.Task,
            nowMs,
            TimeZoneInfo.Local,
            timezoneId: localTzId);

        IsOverdueItem = isOverdue || Presentation.Kind is PresentationKind.Overdue or PresentationKind.PastDueToday or PresentationKind.Missed or PresentationKind.TimerOvertime;
        AllOccurrenceIds = mergedOccurrenceIds is { Count: > 0 } ? mergedOccurrenceIds : [source.Occurrence.Id];
        Subtasks = source.Task.GetSubtasks();
        SubtaskRows = Subtasks.Select(s => new SubtaskRowItem(source.Task.Id, s.Id, s.Title, s.Done)).ToArray();
        TagBadges = source.Tags.Select(TagBadgeItem.FromTag).ToArray();
        TimeSummaryText = BuildTimeSummary(source.Occurrence, source.Task, Presentation, nowMs);
        StatusBadgeText = BuildStatusBadge(source.Occurrence, source.Task, Presentation, AllOccurrenceIds.Count);
    }

    private static string BuildTimeSummary(Occurrence occ, TaskItem task, PresentationModel model, long nowMs)
    {
        if (task.TriggerType == TriggerType.Inbox || !occ.ScheduledAtMs.HasValue)
        {
            return model.Subtitle;
        }

        // For UPCOMING, TaskRow displays AckMode as a separate badge, so avoid duplicating " · 需确认/强提醒".
        if (model.Kind == PresentationKind.Upcoming)
        {
            long effMs = occ.SnoozeUntilMs ?? occ.ScheduledAtMs.Value;
            return ReminderPresentation.FormatRelativeOrShortTime(effMs, nowMs, TimeZoneInfo.Local);
        }

        return model.Subtitle;
    }

    private static string BuildStatusBadge(Occurrence occ, TaskItem task, PresentationModel model, int mergedCount)
    {
        if (mergedCount > 1)
        {
            return $"已错过 {mergedCount} 次";
        }

        return model.Kind switch
        {
            PresentationKind.Missed => ActionCopyCatalog.MissedStateLabel,
            PresentationKind.Snoozed => "已推迟",
            PresentationKind.AlarmRinging or PresentationKind.Nagging => ReminderPresentation.FormatNagCountSummary(occ, task),
            PresentationKind.Delivered => "已提醒",
            _ => string.Empty
        };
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
        PresentationModel model = ReminderPresentation.Of(
            Source.Occurrence,
            Source.Task,
            nowMs,
            TimeZoneInfo.Local,
            timezoneId: TimeZoneHelper.GetDefaultIanaTimeZoneId());

        long remainingMs = _targetMs - nowMs;
        StatusTone = model.Accent.ToToneString();

        if (model.Kind == PresentationKind.TimerOvertime || remainingMs <= 0)
        {
            IsOverdue = true;
            RemainingText = $"+{ReminderPresentation.FormatClockDuration(Math.Max(0L, -remainingMs))}";
            ProgressPercent = 100;
            StatusText = Source.Occurrence.NagCount > 0
                ? $"已到点 · {ReminderPresentation.FormatNagCountSummary(Source.Occurrence, Source.Task)}"
                : model.Subtitle;
        }
        else
        {
            IsOverdue = false;
            long remSec = (remainingMs + 999) / 1000;
            RemainingText = RelativeTimeFormatter.FormatTimerSeconds(remSec);
            float elapsedProgress = model.Progress ?? 0f;
            ProgressPercent = Math.Clamp((1.0 - elapsedProgress) * 100.0, 3.0, 100.0);
            StatusText = Source.Occurrence.State == OccurrenceState.Snoozed ? "已延长" : "倒计时中";
        }
    }
}

public sealed partial class TaskListDisplayItem : ObservableObject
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
    public bool IsRunningTimer { get; private set; }

    [ObservableProperty]
    public partial string RunningTimerLabel { get; set; }

    public void UpdateRunningRemaining(bool isRunning, string? remainingText)
    {
        IsRunningTimer = isRunning;
        RunningTimerLabel = isRunning && !string.IsNullOrWhiteSpace(remainingText)
            ? $"运行中 · {remainingText}"
            : isRunning ? "运行中" : "开始计时";
    }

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

    public PresentationModel? NextPresentation { get; }

    public string AckBadgeText => Task.AckMode == AckMode.Notify ? string.Empty : Task.AckMode.ToDisplayName();
    public bool HasAckBadge => Task.AckMode != AckMode.Notify;
    public string AckTone => Task.AckMode == AckMode.Alarm ? "Danger" : Task.AckMode == AckMode.Confirm ? "Warning" : "Neutral";

    // E-02a / V2-16: Use ReminderPresentation.IndicatorAccent when an active occurrence exists.
    public string CheckRingTone => NextPresentation is not null
        ? NextPresentation.IndicatorAccent.ToToneString()
        : Task.AckMode == AckMode.Alarm ? "Danger" : "Accent";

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

        // E-02a / N-49: Derive next occurrence status & summary from ReminderPresentation.
        Occurrence? next = source.NextActiveOccurrence;
        if (next is not null)
        {
            string localTzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            NextPresentation = ReminderPresentation.Of(
                next,
                source.Task,
                nowMs,
                TimeZoneInfo.Local,
                timezoneId: localTzId);

            IsNextOverdue = NextPresentation.NeedsAttention ||
                            NextPresentation.Kind is PresentationKind.Overdue or PresentationKind.PastDueToday or PresentationKind.Missed or PresentationKind.TimerOvertime;

            if (NextPresentation.Kind == PresentationKind.Upcoming)
            {
                long? effMs = next.SnoozeUntilMs ?? next.ScheduledAtMs;
                NextOccurrenceText = effMs.HasValue
                    ? ReminderPresentation.FormatRelativeOrShortTime(effMs.Value, nowMs, TimeZoneInfo.Local)
                    : string.Empty;
            }
            else
            {
                NextOccurrenceText = NextPresentation.Subtitle;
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
