using System.Text;
using TodoAssistant.Core.Export;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Core.Data;

public sealed record DailyCompletionBucket(
    DateOnly Date,
    int CompletedCount);

public sealed record CompletionStatsSummary(
    int WeekCompletedCount,
    int CurrentStreakDays,
    int ThirtyDayCompletedCount,
    int ScheduledEvaluatedCount,
    int OnTimeCompletedCount,
    double? OnTimeRatePercent,
    IReadOnlyList<DailyCompletionBucket> DailyBuckets);

public sealed partial class TodoRepository
{
    // =========================================================================
    // F-16: Read-Only 60-Day ICS Calendar Export (Zero DB Mutation)
    // =========================================================================

    public async Task<string> ExportUpcomingIcsAsync(
        int daysAhead = 60,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        long now = NowMs(nowMs);
        int clampedDays = Math.Clamp(daysAhead, 1, 365);
        TimeZoneInfo localTz = TimeZoneInfo.Local;
        DateOnly today = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(now, localTz).DateTime);
        (long windowStartMs, _) = TimeZoneHelper.GetLocalDayBoundsMs(today, localTz);
        (_, long windowEndMs) = TimeZoneHelper.GetLocalDayBoundsMs(today.AddDays(clampedDays), localTz);

        List<IcsCalendarEntry> entries = await _database.ExecuteReadAsync(async conn =>
        {
            var tasks = new Dictionary<string, TaskItem>(StringComparer.Ordinal);
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = """
                    SELECT * FROM tasks
                    WHERE deleted = 0 AND archived = 0
                      AND calendar_mode != 'off'
                      AND trigger_type NOT IN ('inbox', 'timer');
                    """;
                await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    TaskItem t = ReadTask(reader);
                    tasks[t.Id] = t;
                }
            }

            if (tasks.Count == 0)
            {
                return new List<IcsCalendarEntry>();
            }

            Dictionary<string, List<TagItem>> tagsMap = await LoadTagsByTaskIdsAsync(
                conn, tasks.Keys.ToList(), cancellationToken).ConfigureAwait(false);

            // Load ALL occurrences (including deleted/done/skipped) for these tasks so virtual expansion never resurrects skipped/deleted slots.
            var existingById = new Dictionary<string, Occurrence>(StringComparer.Ordinal);
            await using (var occCmd = conn.CreateCommand())
            {
                occCmd.CommandText = """
                    SELECT o.*
                    FROM occurrences o
                    INNER JOIN tasks t ON t.id = o.task_id
                    WHERE t.deleted = 0 AND t.archived = 0
                      AND t.calendar_mode != 'off'
                      AND t.trigger_type NOT IN ('inbox', 'timer');
                    """;
                await using var reader = await occCmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    Occurrence o = ReadOccurrence(reader);
                    existingById[o.Id] = o;
                }
            }

            var result = new List<IcsCalendarEntry>();
            var emittedIds = new HashSet<string>(StringComparer.Ordinal);

            // 1. Concrete non-deleted occurrences inside [windowStartMs, windowEndMs] (or active overdue still pending/fired/snoozed)
            foreach (Occurrence occ in existingById.Values)
            {
                if (occ.Deleted || occ.State == OccurrenceState.Skipped) continue;
                if (!tasks.TryGetValue(occ.TaskId, out TaskItem? task)) continue;

                long? effMs = occ.SnoozeUntilMs ?? occ.ScheduledAtMs;
                if (!effMs.HasValue) continue;
                bool isActiveOverdue = effMs.Value < windowStartMs &&
                    occ.State is OccurrenceState.Pending or OccurrenceState.Fired or OccurrenceState.Snoozed;
                if (!isActiveOverdue && (effMs.Value < windowStartMs || effMs.Value > windowEndMs)) continue;

                emittedIds.Add(occ.Id);
                result.Add(BuildIcsEntry(occ.Id, task, effMs.Value, occ.State == OccurrenceState.Done, tagsMap));
            }

            // 2. Virtual read-only expansion for recurring tasks covering full 60-day horizon without mutating DB
            foreach (TaskItem task in tasks.Values)
            {
                if (task.TriggerType is not (TriggerType.RRule or TriggerType.Lunar or TriggerType.Workday))
                {
                    continue;
                }

                long expandStart = EffectiveExpandStart(task, windowStartMs);
                IReadOnlyList<long> timestamps = RecurrenceEngine.Expand(task, expandStart, windowEndMs, _holidays);
                foreach (long ts in timestamps)
                {
                    string occId = RecurrenceEngine.MakeOccurrenceId(task.Id, task.TriggerType, ts);
                    if (existingById.ContainsKey(occId) || !emittedIds.Add(occId))
                    {
                        continue;
                    }

                    result.Add(BuildIcsEntry(occId, task, ts, isCompleted: false, tagsMap));
                }
            }

            return result;
        }, cancellationToken).ConfigureAwait(false);

        return IcsCalendarExporter.BuildCalendar(entries, now);
    }

    private static IcsCalendarEntry BuildIcsEntry(
        string uid,
        TaskItem task,
        long startUtcMs,
        bool isCompleted,
        Dictionary<string, List<TagItem>> tagsMap)
    {
        var desc = new StringBuilder();
        if (!string.IsNullOrWhiteSpace(task.Notes))
        {
            desc.Append(task.Notes.Trim());
        }

        IReadOnlyList<SubtaskItem> subtasks = task.GetSubtasks();
        if (subtasks.Count > 0)
        {
            if (desc.Length > 0) desc.Append('\n');
            foreach (SubtaskItem sub in subtasks)
            {
                desc.Append(sub.Done ? "[x] " : "[ ] ").Append(sub.Title).Append('\n');
            }
        }

        List<string> cats = tagsMap.TryGetValue(task.Id, out List<TagItem>? list)
            ? list.Select(t => t.Name).ToList()
            : [];

        IReadOnlyList<int>? leads = task.TriggerType == TriggerType.Deadline
            ? task.GetLeadReminders()
            : null;

        return new IcsCalendarEntry(
            Uid: uid,
            Title: task.Title,
            Description: desc.ToString().TrimEnd(),
            StartUtcMs: startUtcMs,
            DurationMinutes: 30,
            Categories: cats,
            IsCompleted: isCompleted,
            LeadReminderMinutes: leads);
    }

    // =========================================================================
    // F-19: Read-Only Completion Statistics & 30-Day Trend (from action_logs)
    // =========================================================================

    public async Task<CompletionStatsSummary> GetCompletionStatsAsync(
        int days = 30,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        long now = NowMs(nowMs);
        int windowDays = Math.Clamp(days, 7, 90);
        TimeZoneInfo localTz = TimeZoneInfo.Local;
        DateOnly today = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(now, localTz).DateTime);

        // ISO week start (Monday)
        int offsetFromMonday = ((int)today.DayOfWeek + 6) % 7;
        DateOnly weekStart = today.AddDays(-offsetFromMonday);
        DateOnly windowStart = today.AddDays(-(windowDays - 1));

        // Fetch up to 180 days of done action_logs so long streaks calculate accurately.
        (long querySinceMs, _) = TimeZoneHelper.GetLocalDayBoundsMs(today.AddDays(-180), localTz);

        return await _database.ExecuteReadAsync(async conn =>
        {
            // Distinct completed occurrences (latest done log per occurrence_id) joined with occurrence scheduled_at_ms
            var completions = new List<(long DoneAtMs, long? ScheduledAtMs)>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = """
                    SELECT MAX(a.at_ms) AS done_at_ms, o.scheduled_at_ms
                    FROM action_logs a
                    LEFT JOIN occurrences o ON o.id = a.occurrence_id
                    WHERE a.action = 'done'
                      AND a.at_ms >= $sinceMs
                      AND (o.id IS NULL OR (o.deleted = 0 AND o.state = 'done'))
                    GROUP BY a.occurrence_id;
                    """;
                cmd.Parameters.AddWithValue("$sinceMs", querySinceMs);

                await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    long doneAtMs = reader.GetInt64(0);
                    long? scheduledAtMs = reader.IsDBNull(1) ? null : reader.GetInt64(1);
                    completions.Add((doneAtMs, scheduledAtMs));
                }
            }

            var countsByDate = new Dictionary<DateOnly, int>();
            int weekCount = 0;
            int windowCount = 0;
            int scheduledEvaluated = 0;
            int onTimeCount = 0;

            foreach ((long doneAtMs, long? scheduledAtMs) in completions)
            {
                DateOnly doneDate = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(doneAtMs, localTz).DateTime);
                countsByDate[doneDate] = countsByDate.TryGetValue(doneDate, out int cur) ? cur + 1 : 1;

                if (doneDate >= weekStart && doneDate <= today)
                {
                    weekCount++;
                }

                if (doneDate >= windowStart && doneDate <= today)
                {
                    windowCount++;
                    if (scheduledAtMs.HasValue)
                    {
                        scheduledEvaluated++;
                        DateOnly scheduledDate = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(scheduledAtMs.Value, localTz).DateTime);
                        // Completed on or before scheduled local date counts as on-time.
                        if (doneDate <= scheduledDate)
                        {
                            onTimeCount++;
                        }
                    }
                }
            }

            // Compute current consecutive-day streak ending at today (or yesterday if nothing done today yet).
            int streak = 0;
            DateOnly cursor = countsByDate.ContainsKey(today) ? today : today.AddDays(-1);
            while (countsByDate.TryGetValue(cursor, out int c) && c > 0)
            {
                streak++;
                cursor = cursor.AddDays(-1);
            }

            var buckets = new List<DailyCompletionBucket>(windowDays);
            for (int i = 0; i < windowDays; i++)
            {
                DateOnly d = windowStart.AddDays(i);
                countsByDate.TryGetValue(d, out int count);
                buckets.Add(new DailyCompletionBucket(d, count));
            }

            double? onTimeRate = scheduledEvaluated > 0
                ? Math.Round(onTimeCount * 100.0 / scheduledEvaluated, 1)
                : null;

            return new CompletionStatsSummary(
                WeekCompletedCount: weekCount,
                CurrentStreakDays: streak,
                ThirtyDayCompletedCount: windowCount,
                ScheduledEvaluatedCount: scheduledEvaluated,
                OnTimeCompletedCount: onTimeCount,
                OnTimeRatePercent: onTimeRate,
                DailyBuckets: buckets);
        }, cancellationToken).ConfigureAwait(false);
    }
}
