namespace TodoAssistant.Core.Presentation;

/// <summary>
/// Cross-platform canonical occurrence presentation kinds matching Android
/// <c>com.todoassistant.domain.presentation.PresentationKind</c> and
/// <c>spec/vectors/presentation_vectors.json</c>.
/// </summary>
public enum PresentationKind
{
    TimerOvertime,
    TimerRunning,
    AlarmRinging,
    Nagging,
    Delivered,
    LeadWarning,
    Snoozed,
    Overdue,
    PastDueToday,
    Missed,
    Upcoming,
    Done
}

public enum PresentationAccent
{
    Danger,
    Warning,
    Accent,
    Ai,
    Success,
    Neutral
}

public enum PresentationIcon
{
    Alarm,
    Timer,
    Confirm,
    Reminder,
    Deadline,
    Snooze,
    Alert,
    Done,
    None
}

public enum PresentationActionKind
{
    Done,
    Extend5m,
    Extend10m,
    Snooze10m,
    Snooze1h,
    SnoozeTonight,
    Acknowledge,
    Open,
    Reschedule,
    Reopen
}

public sealed record PresentationAction(
    PresentationActionKind Kind,
    string Label,
    bool IsPrimary = false);

public sealed record ChronoSpec(
    long BaseEpochMs,
    bool CountDown);

public sealed record PresentationModel(
    PresentationKind Kind,
    string Title,
    string Subtitle,
    PresentationAccent Accent,
    PresentationAccent IndicatorAccent,
    PresentationIcon Icon,
    ChronoSpec? Chronometer = null,
    float? Progress = null,
    IReadOnlyList<PresentationAction>? Actions = null,
    bool IsPriorDayDelivered = false,
    bool NeedsAttention = false)
{
    public IReadOnlyList<PresentationAction> EffectiveActions => Actions ?? [];
}

public static class PresentationEnumExtensions
{
    public static string ToToneString(this PresentationAccent accent) => accent switch
    {
        PresentationAccent.Danger => "Danger",
        PresentationAccent.Warning => "Warning",
        PresentationAccent.Accent => "Accent",
        PresentationAccent.Ai => "Ai",
        PresentationAccent.Success => "Success",
        _ => "Neutral"
    };
}
