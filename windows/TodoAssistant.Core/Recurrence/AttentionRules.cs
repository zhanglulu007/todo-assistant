using TodoAssistant.Core.Models;

namespace TodoAssistant.Core.Recurrence;

public enum AttentionClass
{
    NeedsAttention,
    TimerRunning,
    TodayPending,
    Notified,
    Done,
    Upcoming
}

public static class AttentionClassExtensions
{
    public static string ToWireName(this AttentionClass value) => value switch
    {
        AttentionClass.NeedsAttention => "needs_attention",
        AttentionClass.TimerRunning => "timer_running",
        AttentionClass.TodayPending => "today_pending",
        AttentionClass.Notified => "notified",
        AttentionClass.Done => "done",
        AttentionClass.Upcoming => "upcoming",
        _ => throw new ArgumentOutOfRangeException(nameof(value), value, null)
    };

    public static AttentionClass ParseAttentionClass(string value) => value.Trim().ToLowerInvariant() switch
    {
        "needs_attention" => AttentionClass.NeedsAttention,
        "timer_running" => AttentionClass.TimerRunning,
        "today_pending" => AttentionClass.TodayPending,
        "notified" => AttentionClass.Notified,
        "done" => AttentionClass.Done,
        "upcoming" => AttentionClass.Upcoming,
        _ => throw new ArgumentException($"Unknown AttentionClass: {value}", nameof(value))
    };
}

public sealed record AttentionCounts(
    int NeedsAttention = 0,
    int OvertimeTimers = 0,
    int TimerRunning = 0,
    int TodayPending = 0,
    int TodayNotified = 0,
    int InboxPending = 0)
{
    public int ActiveTimersTotal => TimerRunning + OvertimeTimers;
    public int NonTimerNeedsAttention => Math.Max(0, NeedsAttention - OvertimeTimers);
    public int TodayActionableTotal => NeedsAttention + TodayPending;
}

/// <summary>
/// Unified cross-platform classification of occurrences for "Needs Attention / Overdue",
/// active timers, today pending, notified, done, and upcoming counts (v1.2 Decision D11).
/// Must pass all golden test vectors in spec/vectors/attention_vectors.json.
/// </summary>
public static class AttentionRules
{
    public static AttentionClass Classify(
        Occurrence occurrence,
        TaskItem task,
        long nowMs,
        string timezone)
    {
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(timezone);
        DateTimeOffset localNow = TimeZoneInfo.ConvertTime(DateTimeOffset.FromUnixTimeMilliseconds(nowMs), tz);
        DateOnly localDate = DateOnly.FromDateTime(localNow.DateTime);
        long startOfTodayMs = TimeZoneHelper.LocalDateTimeToUtcMs(localDate, 0, tz);
        long endOfTodayMs = TimeZoneHelper.LocalDateTimeToUtcMs(localDate.AddDays(1), 0, tz);
        return ClassifyWithDayBounds(occurrence, task, nowMs, startOfTodayMs, endOfTodayMs);
    }

    public static AttentionClass ClassifyWithDayBounds(
        Occurrence occurrence,
        TaskItem task,
        long nowMs,
        long startOfTodayMs,
        long endOfTodayMs)
    {
        if (occurrence.State is OccurrenceState.Done or OccurrenceState.Skipped)
        {
            return AttentionClass.Done;
        }

        if (task.TriggerType == TriggerType.Timer)
        {
            if (task.AckMode == AckMode.Notify && occurrence.State == OccurrenceState.Fired)
            {
                return AttentionClass.Notified;
            }

            long? dueMs = occurrence.SnoozeUntilMs ?? occurrence.ScheduledAtMs;
            bool isOvertime = occurrence.State is OccurrenceState.Fired or OccurrenceState.Missed
                || (dueMs.HasValue && dueMs.Value <= nowMs);
            return isOvertime ? AttentionClass.NeedsAttention : AttentionClass.TimerRunning;
        }

        if (task.TriggerType == TriggerType.Inbox)
        {
            return AttentionClass.Upcoming;
        }

        long? effectiveMs = occurrence.SnoozeUntilMs ?? occurrence.ScheduledAtMs;

        if (occurrence.State == OccurrenceState.Missed)
        {
            return AttentionClass.NeedsAttention;
        }

        if (task.AckMode == AckMode.Notify)
        {
            if (occurrence.State == OccurrenceState.Fired)
            {
                return AttentionClass.Notified;
            }

            if (effectiveMs.HasValue && effectiveMs.Value < startOfTodayMs)
            {
                return AttentionClass.Notified;
            }

            return effectiveMs.HasValue && effectiveMs.Value < endOfTodayMs
                ? AttentionClass.TodayPending
                : AttentionClass.Upcoming;
        }

        if (occurrence.State == OccurrenceState.Fired)
        {
            return AttentionClass.NeedsAttention;
        }

        if (occurrence.State == OccurrenceState.Snoozed && effectiveMs.HasValue && effectiveMs.Value <= nowMs)
        {
            return AttentionClass.NeedsAttention;
        }

        if (effectiveMs.HasValue && effectiveMs.Value < startOfTodayMs)
        {
            return AttentionClass.NeedsAttention;
        }

        return effectiveMs.HasValue && effectiveMs.Value < endOfTodayMs
            ? AttentionClass.TodayPending
            : AttentionClass.Upcoming;
    }

    public static AttentionCounts Summarize(
        IEnumerable<OccurrenceWithTask> items,
        long nowMs,
        string timezone)
    {
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(timezone);
        DateTimeOffset localNow = TimeZoneInfo.ConvertTime(DateTimeOffset.FromUnixTimeMilliseconds(nowMs), tz);
        DateOnly localDate = DateOnly.FromDateTime(localNow.DateTime);
        long startOfTodayMs = TimeZoneHelper.LocalDateTimeToUtcMs(localDate, 0, tz);
        long endOfTodayMs = TimeZoneHelper.LocalDateTimeToUtcMs(localDate.AddDays(1), 0, tz);

        int needsAttention = 0;
        int overtimeTimers = 0;
        int timerRunning = 0;
        int todayPending = 0;
        int todayNotified = 0;
        int inboxPending = 0;

        foreach (OccurrenceWithTask item in items)
        {
            Occurrence occ = item.Occurrence;
            TaskItem task = item.Task;
            if (occ.Deleted || task.Deleted || task.Archived)
            {
                continue;
            }

            if (task.TriggerType == TriggerType.Inbox && occ.State is not (OccurrenceState.Done or OccurrenceState.Skipped))
            {
                inboxPending++;
                continue;
            }

            switch (ClassifyWithDayBounds(occ, task, nowMs, startOfTodayMs, endOfTodayMs))
            {
                case AttentionClass.NeedsAttention:
                    needsAttention++;
                    if (task.TriggerType == TriggerType.Timer)
                    {
                        overtimeTimers++;
                    }
                    break;
                case AttentionClass.TimerRunning:
                    timerRunning++;
                    break;
                case AttentionClass.TodayPending:
                    todayPending++;
                    break;
                case AttentionClass.Notified:
                {
                    long? eff = occ.SnoozeUntilMs ?? occ.ScheduledAtMs;
                    if (eff.HasValue && eff.Value >= startOfTodayMs && eff.Value < endOfTodayMs)
                    {
                        todayNotified++;
                    }
                    break;
                }
            }
        }

        return new AttentionCounts(
            NeedsAttention: needsAttention,
            OvertimeTimers: overtimeTimers,
            TimerRunning: timerRunning,
            TodayPending: todayPending,
            TodayNotified: todayNotified,
            InboxPending: inboxPending);
    }
}
