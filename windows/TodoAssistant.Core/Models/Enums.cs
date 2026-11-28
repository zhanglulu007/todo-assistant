namespace TodoAssistant.Core.Models;

public enum TriggerType
{
    Once,
    RRule,
    Interval,
    Timer,
    Deadline,
    Lunar,
    Workday,
    Inbox
}

public enum AckMode
{
    Notify,
    Confirm,
    Alarm
}

public enum CalendarMode
{
    Off,
    Display,
    Remind
}

public enum OccurrenceState
{
    Pending,
    Fired,
    Snoozed,
    Done,
    Skipped,
    Missed
}

public enum ActionLogType
{
    Done,
    Skip,
    Snooze,
    StartTimer,
    Fire,
    Miss,
    Reopen
}

public static class EnumWireExtensions
{
    public static string ToWireString(this TriggerType value) => value switch
    {
        TriggerType.Once => "once",
        TriggerType.RRule => "rrule",
        TriggerType.Interval => "interval",
        TriggerType.Timer => "timer",
        TriggerType.Deadline => "deadline",
        TriggerType.Lunar => "lunar",
        TriggerType.Workday => "workday",
        TriggerType.Inbox => "inbox",
        _ => throw new ArgumentOutOfRangeException(nameof(value), value, null)
    };

    public static TriggerType ParseTriggerType(string? wire) => wire?.Trim().ToLowerInvariant() switch
    {
        "once" => TriggerType.Once,
        "rrule" => TriggerType.RRule,
        "interval" => TriggerType.Interval,
        "timer" => TriggerType.Timer,
        "deadline" => TriggerType.Deadline,
        "lunar" => TriggerType.Lunar,
        "workday" => TriggerType.Workday,
        "inbox" => TriggerType.Inbox,
        _ => throw new ArgumentException($"Unknown TriggerType wire string: '{wire}'.", nameof(wire))
    };

    public static string ToDisplayName(this TriggerType value) => value switch
    {
        TriggerType.Once => "一次性",
        TriggerType.RRule => "固定周期",
        TriggerType.Interval => "完成后间隔",
        TriggerType.Timer => "计时模板",
        TriggerType.Deadline => "截止日",
        TriggerType.Lunar => "农历周期",
        TriggerType.Workday => "工作日",
        TriggerType.Inbox => "收件箱",
        _ => value.ToString()
    };

    public static string ToWireString(this AckMode value) => value switch
    {
        AckMode.Notify => "notify",
        AckMode.Confirm => "confirm",
        AckMode.Alarm => "alarm",
        _ => throw new ArgumentOutOfRangeException(nameof(value), value, null)
    };

    public static AckMode ParseAckMode(string? wire, AckMode fallback = AckMode.Notify) => wire?.Trim().ToLowerInvariant() switch
    {
        "notify" => AckMode.Notify,
        "confirm" => AckMode.Confirm,
        "alarm" => AckMode.Alarm,
        null or "" => fallback,
        _ => throw new ArgumentException($"Unknown AckMode wire string: '{wire}'.", nameof(wire))
    };

    public static bool TryParseAckMode(string? wire, out AckMode mode)
    {
        switch (wire?.Trim().ToLowerInvariant())
        {
            case "notify": mode = AckMode.Notify; return true;
            case "confirm": mode = AckMode.Confirm; return true;
            case "alarm": mode = AckMode.Alarm; return true;
            default: mode = AckMode.Notify; return false;
        }
    }

    public static string ToDisplayName(this AckMode value) => value switch
    {
        AckMode.Notify => "仅通知",
        AckMode.Confirm => "需确认",
        AckMode.Alarm => "强提醒",
        _ => value.ToString()
    };

    public static string ToWireString(this CalendarMode value) => value switch
    {
        CalendarMode.Off => "off",
        CalendarMode.Display => "display",
        CalendarMode.Remind => "remind",
        _ => throw new ArgumentOutOfRangeException(nameof(value), value, null)
    };

    public static CalendarMode ParseCalendarMode(string? wire, CalendarMode fallback = CalendarMode.Display) => wire?.Trim().ToLowerInvariant() switch
    {
        "off" => CalendarMode.Off,
        "display" => CalendarMode.Display,
        "remind" => CalendarMode.Remind,
        null or "" => fallback,
        _ => throw new ArgumentException($"Unknown CalendarMode wire string: '{wire}'.", nameof(wire))
    };

    public static bool TryParseCalendarMode(string? wire, out CalendarMode mode)
    {
        switch (wire?.Trim().ToLowerInvariant())
        {
            case "off": mode = CalendarMode.Off; return true;
            case "display": mode = CalendarMode.Display; return true;
            case "remind": mode = CalendarMode.Remind; return true;
            default: mode = CalendarMode.Display; return false;
        }
    }

    public static string ToDisplayName(this CalendarMode value) => value switch
    {
        CalendarMode.Off => "关闭",
        CalendarMode.Display => "仅日历显示",
        CalendarMode.Remind => "由日历提醒",
        _ => value.ToString()
    };

    public static string ToWireString(this OccurrenceState value) => value switch
    {
        OccurrenceState.Pending => "pending",
        OccurrenceState.Fired => "fired",
        OccurrenceState.Snoozed => "snoozed",
        OccurrenceState.Done => "done",
        OccurrenceState.Skipped => "skipped",
        OccurrenceState.Missed => "missed",
        _ => throw new ArgumentOutOfRangeException(nameof(value), value, null)
    };

    public static OccurrenceState ParseOccurrenceState(string? wire) => wire?.Trim().ToLowerInvariant() switch
    {
        "pending" => OccurrenceState.Pending,
        "fired" => OccurrenceState.Fired,
        "snoozed" => OccurrenceState.Snoozed,
        "done" => OccurrenceState.Done,
        "skipped" => OccurrenceState.Skipped,
        "missed" => OccurrenceState.Missed,
        _ => throw new ArgumentException($"Unknown OccurrenceState wire string: '{wire}'.", nameof(wire))
    };

    public static string ToWireString(this ActionLogType value) => value switch
    {
        ActionLogType.Done => "done",
        ActionLogType.Skip => "skip",
        ActionLogType.Snooze => "snooze",
        ActionLogType.StartTimer => "start_timer",
        ActionLogType.Fire => "fire",
        ActionLogType.Miss => "miss",
        ActionLogType.Reopen => "reopen",
        _ => throw new ArgumentOutOfRangeException(nameof(value), value, null)
    };

    public static ActionLogType ParseActionLogType(string? wire) => wire?.Trim().ToLowerInvariant() switch
    {
        "done" => ActionLogType.Done,
        "skip" => ActionLogType.Skip,
        "snooze" => ActionLogType.Snooze,
        "start_timer" => ActionLogType.StartTimer,
        "fire" => ActionLogType.Fire,
        "miss" => ActionLogType.Miss,
        "reopen" => ActionLogType.Reopen,
        _ => throw new ArgumentException($"Unknown ActionLogType wire string: '{wire}'.", nameof(wire))
    };
}
