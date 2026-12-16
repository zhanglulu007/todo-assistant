using System.Globalization;
using TodoAssistant.Core.Models;

namespace TodoAssistant.Core.Ai;

/// <summary>
/// F-18: Live 300ms offline natural-language preview extracted for Today inline quick-add,
/// QuickAddWindow, and TaskEditorDialog title fields.
/// </summary>
public sealed record InlineQuickAddPreview(
    string RawInput,
    string CleanedTitle,
    TriggerType TriggerType,
    long? DueAtMs,
    string? RRule,
    int? IntervalDays,
    int? TimerMinutes,
    int? TimeOfDayMinutes,
    IReadOnlyList<int> LeadReminders,
    int? LunarMonth,
    int? LunarDay,
    bool LunarIsLeap,
    AckMode? DetectedAckMode,
    bool HasScheduleSignal,
    bool HasAckSignal,
    AiOperation Operation);

public static class QuickAddInlineParser
{
    public static InlineQuickAddPreview? TryParse(
        string? inputText,
        long nowMs,
        string? timezone = null,
        AckMode defaultAckMode = AckMode.Notify)
    {
        string raw = inputText?.Trim() ?? string.Empty;
        if (raw.Length < 2)
        {
            return null;
        }

        // Parse twice with two distinct defaultAckModes to detect whether the user explicitly specified an AckMode.
        AckMode probeAck = defaultAckMode == AckMode.Notify ? AckMode.Confirm : AckMode.Notify;
        AiPlanResult planA = OfflineNaturalLanguageParser.Parse(raw, nowMs, timezone, defaultAckMode: defaultAckMode);
        if (planA.Operations.Count != 1)
        {
            return null;
        }

        AiOperation op = planA.Operations[0];
        if (op.Kind != AiOperationKind.CreateTask)
        {
            return null;
        }

        TriggerType trigger = op.TriggerType ?? TriggerType.Inbox;
        long? dueMs = null;
        if (!string.IsNullOrWhiteSpace(op.DueAtIso) &&
            DateTimeOffset.TryParse(op.DueAtIso, CultureInfo.InvariantCulture, DateTimeStyles.RoundtripKind, out DateTimeOffset dto))
        {
            dueMs = dto.ToUnixTimeMilliseconds();
        }

        bool hasSchedule = trigger != TriggerType.Inbox &&
                           (dueMs.HasValue ||
                            !string.IsNullOrWhiteSpace(op.RRule) ||
                            op.IntervalDays.HasValue ||
                            op.TimerMinutes.HasValue ||
                            (op.LunarMonth.HasValue && op.LunarDay.HasValue) ||
                            trigger == TriggerType.Workday);

        AiPlanResult planB = OfflineNaturalLanguageParser.Parse(raw, nowMs, timezone, defaultAckMode: probeAck);
        AckMode? detectedAck = null;
        if (planB.Operations.Count == 1 && planB.Operations[0].Kind == AiOperationKind.CreateTask)
        {
            AckMode? ackA = op.AckMode;
            AckMode? ackB = planB.Operations[0].AckMode;
            if (ackA.HasValue && ackA == ackB && trigger != TriggerType.Timer)
            {
                detectedAck = ackA;
            }
            else if (trigger == TriggerType.Timer && ackA.HasValue && ackA != AckMode.Confirm)
            {
                detectedAck = ackA;
            }
        }

        bool hasAck = detectedAck.HasValue;
        if (!hasSchedule && !hasAck)
        {
            return null;
        }

        string cleaned = string.IsNullOrWhiteSpace(op.Title) ? raw : op.Title.Trim();
        return new InlineQuickAddPreview(
            RawInput: raw,
            CleanedTitle: cleaned,
            TriggerType: trigger,
            DueAtMs: dueMs,
            RRule: op.RRule,
            IntervalDays: op.IntervalDays,
            TimerMinutes: op.TimerMinutes,
            TimeOfDayMinutes: op.TimeOfDayMinutes,
            LeadReminders: op.LeadReminders ?? [],
            LunarMonth: op.LunarMonth,
            LunarDay: op.LunarDay,
            LunarIsLeap: op.LunarIsLeap ?? false,
            DetectedAckMode: detectedAck,
            HasScheduleSignal: hasSchedule,
            HasAckSignal: hasAck,
            Operation: op);
    }
}
