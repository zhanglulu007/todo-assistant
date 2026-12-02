using TodoAssistant.Core.Models;

namespace TodoAssistant.Core.Recurrence;

public sealed record FireTransitionResult(
    Occurrence Updated,
    bool ShouldNotify,
    bool IsLeadReminder,
    int? LeadMinutesFired,
    ActionLogType? LogAction);

public sealed record OccurrenceTransitionResult(
    Occurrence Updated,
    ActionLogType LogAction);

/// <summary>
/// Deterministic occurrence state machine implementing spec/data-model.md §4 and spec/recurrence.md §3.
/// </summary>
public static class ReminderStateMachine
{
    private const long MinuteMs = 60_000L;

    public static FireTransitionResult OnFire(Occurrence occurrence, TaskItem task, long firedAtMs)
    {
        ArgumentNullException.ThrowIfNull(occurrence);
        ArgumentNullException.ThrowIfNull(task);

        // 1. Terminal states are strict no-ops.
        if (occurrence.State is OccurrenceState.Done or OccurrenceState.Skipped or OccurrenceState.Missed)
        {
            return new FireTransitionResult(occurrence.Clone(), false, false, null, null);
        }

        Occurrence next = occurrence.Clone();
        next.UpdatedAtMs = firedAtMs;

        // 2. Deadline lead reminders before main scheduledAtMs.
        if (task.TriggerType == TriggerType.Deadline &&
            occurrence.ScheduledAtMs.HasValue &&
            firedAtMs < occurrence.ScheduledAtMs.Value &&
            occurrence.State == OccurrenceState.Pending)
        {
            long dueAtMs = occurrence.ScheduledAtMs.Value;
            IReadOnlyList<int> allLeads = task.GetLeadReminders();
            var firedSet = new HashSet<int>(occurrence.GetFiredLeadIndices());

            int? latestFiredLeadMinutes = null;
            foreach (int leadMin in allLeads)
            {
                long leadFireMs = dueAtMs - leadMin * MinuteMs;
                if (leadFireMs <= firedAtMs && firedSet.Add(leadMin))
                {
                    if (latestFiredLeadMinutes is null || leadMin < latestFiredLeadMinutes.Value)
                    {
                        latestFiredLeadMinutes = leadMin;
                    }
                }
            }

            if (latestFiredLeadMinutes.HasValue)
            {
                long nextFireAtMs = dueAtMs;
                foreach (int leadMin in allLeads.OrderDescending())
                {
                    if (!firedSet.Contains(leadMin))
                    {
                        long candidate = dueAtMs - leadMin * MinuteMs;
                        if (candidate > firedAtMs)
                        {
                            nextFireAtMs = candidate;
                            break;
                        }
                    }
                }

                long? remainingSnooze = occurrence.SnoozeUntilMs.HasValue && occurrence.SnoozeUntilMs.Value > firedAtMs
                    ? occurrence.SnoozeUntilMs.Value
                    : null;
                if (remainingSnooze.HasValue && remainingSnooze.Value < nextFireAtMs)
                {
                    nextFireAtMs = remainingSnooze.Value;
                }

                next.SetFiredLeadIndices(firedSet);
                next.State = OccurrenceState.Pending;
                next.SnoozeUntilMs = remainingSnooze;
                next.LastFiredAtMs = firedAtMs;
                next.NextFireAtMs = nextFireAtMs;

                return new FireTransitionResult(
                    Updated: next,
                    ShouldNotify: true,
                    IsLeadReminder: true,
                    LeadMinutesFired: latestFiredLeadMinutes,
                    LogAction: ActionLogType.Fire);
            }

            // R-01: Snoozed pre-due deadline lead firing before scheduledAtMs.
            if (occurrence.SnoozeUntilMs.HasValue && firedAtMs >= occurrence.SnoozeUntilMs.Value)
            {
                long nextFireAtMs = dueAtMs;
                foreach (int leadMin in allLeads.OrderDescending())
                {
                    if (!firedSet.Contains(leadMin))
                    {
                        long candidate = dueAtMs - leadMin * MinuteMs;
                        if (candidate > firedAtMs)
                        {
                            nextFireAtMs = candidate;
                            break;
                        }
                    }
                }

                next.State = OccurrenceState.Pending;
                next.SnoozeUntilMs = null;
                next.LastFiredAtMs = firedAtMs;
                next.NextFireAtMs = nextFireAtMs;

                return new FireTransitionResult(
                    Updated: next,
                    ShouldNotify: true,
                    IsLeadReminder: true,
                    LeadMinutesFired: null,
                    LogAction: ActionLogType.Fire);
            }

            // Spurious early wake before scheduledAtMs.
            long? nextLeadOrDue = ComputeInitialNextFireAt(task, dueAtMs, firedAtMs, firedSet);
            long? pendingSnooze = occurrence.SnoozeUntilMs.HasValue && occurrence.SnoozeUntilMs.Value > firedAtMs
                ? occurrence.SnoozeUntilMs.Value
                : null;
            long earliest = nextLeadOrDue ?? dueAtMs;
            if (pendingSnooze.HasValue && pendingSnooze.Value < earliest)
            {
                earliest = pendingSnooze.Value;
            }
            next.NextFireAtMs = earliest;
            return new FireTransitionResult(next, false, false, null, null);
        }

        // 3. Main due fire, snooze fire, or nag repeat.
        next.LastFiredAtMs = firedAtMs;

        if (task.AckMode == AckMode.Notify)
        {
            if (task.TriggerType == TriggerType.Timer)
            {
                // Decision D3: NOTIFY timer auto-completes on due.
                next.State = OccurrenceState.Done;
                next.NagCount = occurrence.NagCount + 1;
                next.CompletedAtMs = firedAtMs;
                next.SnoozeUntilMs = null;
                next.NextFireAtMs = null;
                return new FireTransitionResult(next, true, false, null, ActionLogType.Done);
            }
            next.State = OccurrenceState.Fired;
            next.NagCount = occurrence.NagCount + 1;
            next.SnoozeUntilMs = null;
            next.NextFireAtMs = null;
            return new FireTransitionResult(next, true, false, null, ActionLogType.Fire);
        }

        // AckMode is Confirm or Alarm.
        NagPolicy policy = task.GetNagPolicy();
        int newNagCount = occurrence.NagCount + 1;
        long intervalMs = policy.IntervalMinutes * MinuteMs;

        // Check maxCount limit reached on previous final fire -> transition to missed without notifying.
        if (policy.MaxCount > 0 && newNagCount > policy.MaxCount)
        {
            next.State = OccurrenceState.Missed;
            next.NagCount = occurrence.NagCount;
            next.SnoozeUntilMs = null;
            next.NextFireAtMs = null;
            return new FireTransitionResult(next, false, false, null, ActionLogType.Miss);
        }

        // Unlimited maxCount (0): enforce graceMinutes relative to scheduledAtMs.
        if (policy.MaxCount == 0 &&
            policy.GraceMinutes > 0 &&
            occurrence.ScheduledAtMs.HasValue &&
            firedAtMs >= occurrence.ScheduledAtMs.Value + policy.GraceMinutes * MinuteMs)
        {
            next.State = OccurrenceState.Missed;
            next.NagCount = occurrence.NagCount;
            next.SnoozeUntilMs = null;
            next.NextFireAtMs = null;
            return new FireTransitionResult(next, false, false, null, ActionLogType.Miss);
        }

        // Post due/nag notification (including final nag when newNagCount == maxCount, which schedules the miss-check deadline).
        next.State = OccurrenceState.Fired;
        next.NagCount = newNagCount;
        next.SnoozeUntilMs = null;
        next.NextFireAtMs = firedAtMs + intervalMs;

        return new FireTransitionResult(next, true, false, null, ActionLogType.Fire);
    }

    public static OccurrenceTransitionResult OnSnooze(Occurrence occurrence, long snoozeUntilMs, long nowMs) =>
        OnSnooze(occurrence, null, snoozeUntilMs, nowMs);

    public static OccurrenceTransitionResult OnSnooze(Occurrence occurrence, TaskItem? task, long snoozeUntilMs, long nowMs)
    {
        ArgumentNullException.ThrowIfNull(occurrence);

        Occurrence next = occurrence.Clone();
        if (task is not null &&
            task.TriggerType == TriggerType.Deadline &&
            occurrence.ScheduledAtMs.HasValue &&
            snoozeUntilMs < occurrence.ScheduledAtMs.Value &&
            occurrence.State == OccurrenceState.Pending)
        {
            long dueAtMs = occurrence.ScheduledAtMs.Value;
            IReadOnlyList<int> allLeads = task.GetLeadReminders();
            var firedSet = new HashSet<int>(occurrence.GetFiredLeadIndices());
            long nextFire = Math.Min(snoozeUntilMs, dueAtMs);
            foreach (int leadMin in allLeads)
            {
                if (!firedSet.Contains(leadMin))
                {
                    long candidate = dueAtMs - leadMin * MinuteMs;
                    if (candidate > nowMs && candidate < nextFire)
                    {
                        nextFire = candidate;
                    }
                }
            }

            next.State = OccurrenceState.Pending;
            next.SnoozeUntilMs = snoozeUntilMs;
            next.NextFireAtMs = nextFire;
            next.CompletedAtMs = null;
            next.UpdatedAtMs = nowMs;
            return new OccurrenceTransitionResult(next, ActionLogType.Snooze);
        }

        next.State = OccurrenceState.Snoozed;
        next.SnoozeUntilMs = snoozeUntilMs;
        next.NextFireAtMs = snoozeUntilMs;
        next.NagCount = 0; // Fresh nag cycle after snooze expires.
        next.CompletedAtMs = null;
        next.UpdatedAtMs = nowMs;

        return new OccurrenceTransitionResult(next, ActionLogType.Snooze);
    }

    public static OccurrenceTransitionResult OnDone(Occurrence occurrence, long completedAtMs)
    {
        ArgumentNullException.ThrowIfNull(occurrence);

        Occurrence next = occurrence.Clone();
        next.State = OccurrenceState.Done;
        next.CompletedAtMs = completedAtMs;
        next.NextFireAtMs = null;
        next.SnoozeUntilMs = null;
        next.UpdatedAtMs = completedAtMs;

        return new OccurrenceTransitionResult(next, ActionLogType.Done);
    }

    public static OccurrenceTransitionResult OnSkip(Occurrence occurrence, long skippedAtMs)
    {
        ArgumentNullException.ThrowIfNull(occurrence);

        Occurrence next = occurrence.Clone();
        next.State = OccurrenceState.Skipped;
        next.CompletedAtMs = skippedAtMs;
        next.NextFireAtMs = null;
        next.SnoozeUntilMs = null;
        next.UpdatedAtMs = skippedAtMs;

        return new OccurrenceTransitionResult(next, ActionLogType.Skip);
    }

    public static OccurrenceTransitionResult OnReopen(Occurrence occurrence, TaskItem task, long nowMs)
    {
        ArgumentNullException.ThrowIfNull(occurrence);
        ArgumentNullException.ThrowIfNull(task);

        Occurrence next = occurrence.Clone();
        next.State = OccurrenceState.Pending;
        next.CompletedAtMs = null;
        next.SnoozeUntilMs = null;
        next.NagCount = 0;
        next.UpdatedAtMs = nowMs;

        if (task.TriggerType == TriggerType.Inbox || !next.ScheduledAtMs.HasValue)
        {
            next.NextFireAtMs = null;
        }
        else if (next.ScheduledAtMs.Value > nowMs)
        {
            next.NextFireAtMs = ComputeInitialNextFireAt(task, next.ScheduledAtMs.Value, nowMs, next.GetFiredLeadIndices());
        }
        else
        {
            // Past scheduled time reopened manually: keep pending without immediately refiring a stale toast.
            next.NextFireAtMs = null;
        }

        return new OccurrenceTransitionResult(next, ActionLogType.Reopen);
    }

    public static long? ComputeInitialNextFireAt(
        TaskItem task,
        long? scheduledAtMs,
        long nowMs,
        IReadOnlyCollection<int>? alreadyFiredLeads = null)
    {
        if (task.TriggerType == TriggerType.Inbox || !scheduledAtMs.HasValue)
        {
            return null;
        }

        long dueMs = scheduledAtMs.Value;
        if (task.TriggerType != TriggerType.Deadline)
        {
            return dueMs;
        }

        IReadOnlyList<int> leads = task.GetLeadReminders();
        if (leads.Count == 0)
        {
            return dueMs;
        }

        var firedSet = alreadyFiredLeads is null
            ? new HashSet<int>()
            : new HashSet<int>(alreadyFiredLeads);

        var unfiredLeadTimes = leads
            .Where(m => !firedSet.Contains(m))
            .Select(m => dueMs - m * MinuteMs)
            .Order()
            .ToList();

        // Earliest lead point strictly in the future, or a lead point within the last 5 minutes.
        long? recentWithin5Min = null;
        foreach (long t in unfiredLeadTimes)
        {
            if (t <= nowMs && nowMs - t <= 5 * MinuteMs)
            {
                recentWithin5Min = t;
            }
            else if (t > nowMs)
            {
                return recentWithin5Min ?? t;
            }
        }

        return recentWithin5Min ?? dueMs;
    }

    /// <summary>
    /// Preset snooze "今晚": today 20:00 local time if now &lt; today 19:30; otherwise tomorrow 09:00 local time.
    /// </summary>
    public static long ComputeSnoozeTonightMs(long nowMs, string timezone)
    {
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(timezone);
        DateTimeOffset localNow = TimeZoneHelper.UtcMsToZoned(nowMs, tz);
        DateOnly localDate = DateOnly.FromDateTime(localNow.DateTime);
        TimeSpan cutoff = new(19, 30, 0);

        if (localNow.TimeOfDay < cutoff)
        {
            return TimeZoneHelper.LocalDateTimeToUtcMs(localDate, 20 * 60, tz);
        }

        return TimeZoneHelper.LocalDateTimeToUtcMs(localDate.AddDays(1), 9 * 60, tz);
    }
}
