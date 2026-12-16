using System.Text.Json;
using System.Text.RegularExpressions;
using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Sync;
using TodoAssistant.Core.Undo;

namespace TodoAssistant.Core.Data;

public sealed partial class TodoRepository
{
    // =========================================================================
    // Queries
    // =========================================================================

    public async Task<TodayViewData> GetTodayViewAsync(
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        long now = NowMs(nowMs);
        TimeZoneInfo localTz = TimeZoneInfo.Local;
        DateOnly localToday = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(now, localTz).DateTime);
        (long todayStartMs, long todayEndMs) = TimeZoneHelper.GetLocalDayBoundsMs(localToday, localTz);

        return await _database.ExecuteReadAsync(async conn =>
        {
            var rows = new List<(Occurrence Occ, TaskItem Task)>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = """
                    SELECT
                        o.id, o.task_id, o.scheduled_at_ms, o.state, o.snooze_until_ms, o.nag_count,
                        o.fired_lead_indices_json, o.next_fire_at_ms, o.last_fired_at_ms, o.completed_at_ms,
                        o.updated_at_ms, o.hlc, o.deleted, o.local_seq,
                        t.id, t.title, t.notes, t.trigger_type, t.rrule, t.interval_days, t.timer_minutes,
                        t.due_at_ms, t.time_of_day_minutes, t.timezone, t.lead_reminders_json,
                        t.lunar_month, t.lunar_day, t.lunar_is_leap, t.ack_mode, t.nag_policy_json,
                        t.calendar_mode, t.subtasks_json, t.archived, t.created_at_ms, t.updated_at_ms,
                        t.hlc, t.deleted, t.local_seq
                    FROM occurrences o
                    INNER JOIN tasks t ON t.id = o.task_id
                    WHERE o.deleted = 0 AND t.deleted = 0 AND t.archived = 0
                      AND (
                          (t.trigger_type = 'timer' AND o.state IN ('pending', 'fired', 'snoozed', 'missed'))
                          OR (t.trigger_type = 'inbox' AND o.state = 'pending')
                          OR (o.state IN ('pending', 'fired', 'snoozed', 'missed')
                              AND (o.scheduled_at_ms <= $todayEnd OR (o.snooze_until_ms IS NOT NULL AND o.snooze_until_ms <= $todayEnd)))
                          OR (o.state IN ('done', 'skipped')
                              AND ((o.completed_at_ms BETWEEN $todayStart AND $todayEnd)
                                   OR (o.scheduled_at_ms BETWEEN $todayStart AND $todayEnd)))
                      )
                    ORDER BY COALESCE(o.snooze_until_ms, o.scheduled_at_ms, t.created_at_ms) ASC;
                    """;
                cmd.Parameters.AddWithValue("$todayStart", todayStartMs);
                cmd.Parameters.AddWithValue("$todayEnd", todayEndMs);

                await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    rows.Add((ReadOccurrence(reader, 0), ReadTask(reader, 14)));
                }
            }

            Dictionary<string, List<TagItem>> tagsMap = await LoadTagsByTaskIdsAsync(
                conn,
                rows.Select(r => r.Task.Id).Distinct(StringComparer.Ordinal).ToList(),
                cancellationToken).ConfigureAwait(false);

            var activeTimers = new List<OccurrenceWithTask>();
            var overdue = new List<OccurrenceWithTask>();
            var todayActive = new List<OccurrenceWithTask>();
            var todayCompleted = new List<OccurrenceWithTask>();
            var inboxPending = new List<OccurrenceWithTask>();

            foreach (var (occ, task) in rows)
            {
                IReadOnlyList<TagItem> tags = tagsMap.TryGetValue(task.Id, out List<TagItem>? tList) ? tList : [];
                var item = new OccurrenceWithTask(occ, task, tags);
                AttentionClass attentionClass = AttentionRules.ClassifyWithDayBounds(
                    occ,
                    task,
                    now,
                    todayStartMs,
                    todayEndMs + 1L);

                if (attentionClass == AttentionClass.Done)
                {
                    todayCompleted.Add(item);
                    continue;
                }

                if (task.TriggerType == TriggerType.Timer)
                {
                    if (attentionClass == AttentionClass.NeedsAttention)
                    {
                        overdue.Add(item);
                    }
                    else if (attentionClass == AttentionClass.TimerRunning)
                    {
                        activeTimers.Add(item);
                    }
                    else if (attentionClass == AttentionClass.Notified)
                    {
                        long effectiveMs = occ.SnoozeUntilMs ?? occ.ScheduledAtMs ?? todayStartMs;
                        if (effectiveMs >= todayStartMs && effectiveMs <= todayEndMs)
                        {
                            todayActive.Add(item);
                        }
                    }
                    continue;
                }

                if (task.TriggerType == TriggerType.Inbox)
                {
                    inboxPending.Add(item);
                    continue;
                }

                switch (attentionClass)
                {
                    case AttentionClass.NeedsAttention:
                        overdue.Add(item);
                        break;
                    case AttentionClass.TodayPending:
                        todayActive.Add(item);
                        break;
                    case AttentionClass.Notified:
                    {
                        long effectiveMs = occ.SnoozeUntilMs ?? occ.ScheduledAtMs ?? todayStartMs;
                        if (effectiveMs >= todayStartMs && effectiveMs <= todayEndMs)
                        {
                            todayActive.Add(item);
                        }
                        break;
                    }
                }
            }

            todayCompleted.Sort((a, b) =>
                (b.Occurrence.CompletedAtMs ?? b.Occurrence.UpdatedAtMs)
                .CompareTo(a.Occurrence.CompletedAtMs ?? a.Occurrence.UpdatedAtMs));

            return new TodayViewData(activeTimers, overdue, todayActive, todayCompleted, inboxPending);
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<IReadOnlyList<TaskWithTags>> GetTasksAsync(
        TriggerType? triggerType = null,
        string? tagId = null,
        string? searchQuery = null,
        bool includeArchived = false,
        PlanSortOrder sortOrder = PlanSortOrder.NextReminder,
        bool archivedOnly = false,
        CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            var tasks = new List<TaskItem>();
            await using (var cmd = conn.CreateCommand())
            {
                var conditions = new List<string>
                {
                    "t.deleted = 0",
                    // F-23 / N-28: Exclude ephemeral ad-hoc timer tasks from templates & All Tasks lists.
                    "NOT EXISTS (SELECT 1 FROM adhoc_timer_tasks a WHERE a.task_id = t.id)"
                };
                if (archivedOnly)
                {
                    conditions.Add("t.archived = 1");
                }
                else if (!includeArchived)
                {
                    conditions.Add("t.archived = 0");
                }

                if (triggerType.HasValue)
                {
                    conditions.Add("t.trigger_type = $triggerType");
                    cmd.Parameters.AddWithValue("$triggerType", triggerType.Value.ToWireString());
                }

                if (!string.IsNullOrWhiteSpace(tagId))
                {
                    conditions.Add("""
                        EXISTS (
                            SELECT 1 FROM task_tags tt
                            WHERE tt.task_id = t.id AND tt.tag_id = $tagId AND tt.deleted = 0
                        )
                        """);
                    cmd.Parameters.AddWithValue("$tagId", tagId);
                }

                if (!string.IsNullOrWhiteSpace(searchQuery))
                {
                    // S-21 + F-08: Escape SQL LIKE wildcards (\, %, _) and search title, notes, subtasks (json_each), and tag names.
                    string escaped = searchQuery.Trim()
                        .Replace("\\", "\\\\", StringComparison.Ordinal)
                        .Replace("%", "\\%", StringComparison.Ordinal)
                        .Replace("_", "\\_", StringComparison.Ordinal);
                    conditions.Add("""
                        (
                            t.title LIKE $search ESCAPE '\'
                            OR t.notes LIKE $search ESCAPE '\'
                            OR (
                                json_valid(t.subtasks_json)
                                AND EXISTS (
                                    SELECT 1 FROM json_each(t.subtasks_json) je
                                    WHERE json_extract(je.value, '$.title') LIKE $search ESCAPE '\'
                                )
                            )
                            OR EXISTS (
                                SELECT 1 FROM task_tags stt
                                INNER JOIN tags sg ON sg.id = stt.tag_id
                                WHERE stt.task_id = t.id AND stt.deleted = 0 AND sg.deleted = 0
                                  AND sg.name LIKE $search ESCAPE '\'
                            )
                        )
                        """);
                    cmd.Parameters.AddWithValue("$search", $"%{escaped}%");
                }

                cmd.CommandText = $"""
                    SELECT t.*
                    FROM tasks t
                    WHERE {string.Join(" AND ", conditions)}
                    ORDER BY t.archived ASC, t.updated_at_ms DESC;
                    """;

                await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    tasks.Add(ReadTask(reader));
                }
            }

            if (tasks.Count == 0)
            {
                return (IReadOnlyList<TaskWithTags>)[];
            }

            List<string> ids = tasks.Select(t => t.Id).ToList();
            Dictionary<string, List<TagItem>> tagsMap = await LoadTagsByTaskIdsAsync(conn, ids, cancellationToken).ConfigureAwait(false);
            Dictionary<string, Occurrence> nextOccMap = await LoadNextActiveOccurrenceByTaskIdsAsync(conn, ids, cancellationToken).ConfigureAwait(false);

            var assembled = tasks.Select(t => new TaskWithTags(
                t,
                tagsMap.TryGetValue(t.Id, out List<TagItem>? list) ? list : [],
                nextOccMap.TryGetValue(t.Id, out Occurrence? occ) ? occ : null)).ToList();

            SortTaskWithTags(assembled, sortOrder);

            return (IReadOnlyList<TaskWithTags>)assembled;
        }, cancellationToken).ConfigureAwait(false);
    }

    private static void SortTaskWithTags(List<TaskWithTags> assembled, PlanSortOrder sortOrder)
    {
        assembled.Sort((a, b) =>
        {
            // F-07: Archived tasks ALWAYS sort last regardless of selected sort order.
            int archCmp = a.Task.Archived.CompareTo(b.Task.Archived);
            if (archCmp != 0)
            {
                return archCmp;
            }

            switch (sortOrder)
            {
                case PlanSortOrder.CreatedAt:
                {
                    int createdCmp = b.Task.CreatedAtMs.CompareTo(a.Task.CreatedAtMs);
                    if (createdCmp != 0) return createdCmp;
                    break;
                }
                case PlanSortOrder.Title:
                {
                    int titleCmp = StringComparer.CurrentCultureIgnoreCase.Compare(a.Task.Title, b.Task.Title);
                    if (titleCmp != 0) return titleCmp;
                    break;
                }
                case PlanSortOrder.TriggerType:
                {
                    int typeCmp = ((int)a.Task.TriggerType).CompareTo((int)b.Task.TriggerType);
                    if (typeCmp != 0) return typeCmp;
                    break;
                }
            }

            // Default / tie-breaker: next reminder time (SnoozeUntilMs ?? ScheduledAtMs), undated after timed.
            long? timeA = GetEffectiveSortTimeMs(a);
            long? timeB = GetEffectiveSortTimeMs(b);
            if (timeA.HasValue && timeB.HasValue)
            {
                int timeCmp = timeA.Value.CompareTo(timeB.Value);
                if (timeCmp != 0) return timeCmp;
            }
            else if (timeA.HasValue != timeB.HasValue)
            {
                return timeA.HasValue ? -1 : 1;
            }

            return b.Task.UpdatedAtMs.CompareTo(a.Task.UpdatedAtMs);
        });
    }

    private static long? GetEffectiveSortTimeMs(TaskWithTags item)
    {
        if (item.Task.TriggerType is TriggerType.Inbox or TriggerType.Timer)
        {
            return item.NextActiveOccurrence?.SnoozeUntilMs ?? item.NextActiveOccurrence?.ScheduledAtMs;
        }

        return item.NextActiveOccurrence?.SnoozeUntilMs
               ?? item.NextActiveOccurrence?.ScheduledAtMs
               ?? item.Task.DueAtMs;
    }

    public async Task<int> GetArchivedTaskCountAsync(CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT COUNT(*)
                FROM tasks t
                WHERE t.deleted = 0
                  AND t.archived = 1
                  AND NOT EXISTS (SELECT 1 FROM adhoc_timer_tasks a WHERE a.task_id = t.id);
                """;
            object? scalar = await cmd.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
            return scalar is null || scalar is DBNull ? 0 : Convert.ToInt32(scalar);
        }, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>
    /// N-06 / I-03: Fetches upcoming future occurrences in (fromMsExclusive, toMsInclusive] for Today's "接下来" preview.
    /// </summary>
    public async Task<IReadOnlyList<OccurrenceWithTask>> GetUpcomingPreviewAsync(
        long fromMsExclusive,
        long toMsInclusive,
        int limit = 5,
        CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            var rows = new List<(Occurrence Occ, TaskItem Task)>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = """
                    SELECT
                        o.id, o.task_id, o.scheduled_at_ms, o.state, o.snooze_until_ms, o.nag_count,
                        o.fired_lead_indices_json, o.next_fire_at_ms, o.last_fired_at_ms, o.completed_at_ms,
                        o.updated_at_ms, o.hlc, o.deleted, o.local_seq,
                        t.id, t.title, t.notes, t.trigger_type, t.rrule, t.interval_days, t.timer_minutes,
                        t.due_at_ms, t.time_of_day_minutes, t.timezone, t.lead_reminders_json,
                        t.lunar_month, t.lunar_day, t.lunar_is_leap, t.ack_mode, t.nag_policy_json,
                        t.calendar_mode, t.subtasks_json, t.archived, t.created_at_ms, t.updated_at_ms,
                        t.hlc, t.deleted, t.local_seq
                    FROM occurrences o
                    INNER JOIN tasks t ON t.id = o.task_id
                    WHERE o.deleted = 0 AND t.deleted = 0 AND t.archived = 0
                      AND t.trigger_type NOT IN ('inbox', 'timer')
                      AND o.state IN ('pending', 'snoozed')
                      AND COALESCE(o.snooze_until_ms, o.scheduled_at_ms) > $fromMs
                      AND COALESCE(o.snooze_until_ms, o.scheduled_at_ms) <= $toMs
                    ORDER BY COALESCE(o.snooze_until_ms, o.scheduled_at_ms) ASC
                    LIMIT $limit;
                    """;
                cmd.Parameters.AddWithValue("$fromMs", fromMsExclusive);
                cmd.Parameters.AddWithValue("$toMs", toMsInclusive);
                cmd.Parameters.AddWithValue("$limit", Math.Max(1, limit));

                await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    rows.Add((ReadOccurrence(reader, 0), ReadTask(reader, 14)));
                }
            }

            Dictionary<string, List<TagItem>> tagsMap = await LoadTagsByTaskIdsAsync(
                conn,
                rows.Select(r => r.Task.Id).Distinct(StringComparer.Ordinal).ToList(),
                cancellationToken).ConfigureAwait(false);

            return (IReadOnlyList<OccurrenceWithTask>)rows
                .Select(r => new OccurrenceWithTask(r.Occ, r.Task, tagsMap.TryGetValue(r.Task.Id, out List<TagItem>? list) ? list : []))
                .ToList();
        }, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>
    /// I-03: Fetches occurrences scheduled on a specific local date (used by Today's 7-day date strip).
    /// </summary>
    public async Task<(IReadOnlyList<OccurrenceWithTask> Active, IReadOnlyList<OccurrenceWithTask> Completed)> GetOccurrencesForDateAsync(
        DateOnly localDate,
        CancellationToken cancellationToken = default)
    {
        TimeZoneInfo localTz = TimeZoneInfo.Local;
        (long dayStartMs, long dayEndMs) = TimeZoneHelper.GetLocalDayBoundsMs(localDate, localTz);

        return await _database.ExecuteReadAsync(async conn =>
        {
            var rows = new List<(Occurrence Occ, TaskItem Task)>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = """
                    SELECT
                        o.id, o.task_id, o.scheduled_at_ms, o.state, o.snooze_until_ms, o.nag_count,
                        o.fired_lead_indices_json, o.next_fire_at_ms, o.last_fired_at_ms, o.completed_at_ms,
                        o.updated_at_ms, o.hlc, o.deleted, o.local_seq,
                        t.id, t.title, t.notes, t.trigger_type, t.rrule, t.interval_days, t.timer_minutes,
                        t.due_at_ms, t.time_of_day_minutes, t.timezone, t.lead_reminders_json,
                        t.lunar_month, t.lunar_day, t.lunar_is_leap, t.ack_mode, t.nag_policy_json,
                        t.calendar_mode, t.subtasks_json, t.archived, t.created_at_ms, t.updated_at_ms,
                        t.hlc, t.deleted, t.local_seq
                    FROM occurrences o
                    INNER JOIN tasks t ON t.id = o.task_id
                    WHERE o.deleted = 0 AND t.deleted = 0 AND t.archived = 0
                      AND t.trigger_type != 'inbox'
                      AND COALESCE(o.snooze_until_ms, o.scheduled_at_ms) BETWEEN $startMs AND $endMs
                    ORDER BY COALESCE(o.snooze_until_ms, o.scheduled_at_ms) ASC;
                    """;
                cmd.Parameters.AddWithValue("$startMs", dayStartMs);
                cmd.Parameters.AddWithValue("$endMs", dayEndMs);

                await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    rows.Add((ReadOccurrence(reader, 0), ReadTask(reader, 14)));
                }
            }

            Dictionary<string, List<TagItem>> tagsMap = await LoadTagsByTaskIdsAsync(
                conn,
                rows.Select(r => r.Task.Id).Distinct(StringComparer.Ordinal).ToList(),
                cancellationToken).ConfigureAwait(false);

            var active = new List<OccurrenceWithTask>();
            var completed = new List<OccurrenceWithTask>();
            foreach (var (occ, task) in rows)
            {
                var item = new OccurrenceWithTask(occ, task, tagsMap.TryGetValue(task.Id, out List<TagItem>? list) ? list : []);
                if (occ.State is OccurrenceState.Done or OccurrenceState.Skipped)
                {
                    completed.Add(item);
                }
                else
                {
                    active.Add(item);
                }
            }

            return ((IReadOnlyList<OccurrenceWithTask>)active, (IReadOnlyList<OccurrenceWithTask>)completed);
        }, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>
    /// I-03: Returns the set of local dates in [startDate, startDate + days - 1] that have at least one active occurrence.
    /// </summary>
    public async Task<HashSet<DateOnly>> GetDatesWithActiveTasksAsync(
        DateOnly startDate,
        int days,
        CancellationToken cancellationToken = default)
    {
        TimeZoneInfo localTz = TimeZoneInfo.Local;
        (long rangeStartMs, _) = TimeZoneHelper.GetLocalDayBoundsMs(startDate, localTz);
        (_, long rangeEndMs) = TimeZoneHelper.GetLocalDayBoundsMs(startDate.AddDays(Math.Max(1, days) - 1), localTz);

        return await _database.ExecuteReadAsync(async conn =>
        {
            var dates = new HashSet<DateOnly>();
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT COALESCE(o.snooze_until_ms, o.scheduled_at_ms) AS eff_ms
                FROM occurrences o
                INNER JOIN tasks t ON t.id = o.task_id
                WHERE o.deleted = 0 AND t.deleted = 0 AND t.archived = 0
                  AND t.trigger_type NOT IN ('inbox', 'timer')
                  AND o.state IN ('pending', 'fired', 'snoozed', 'missed')
                  AND COALESCE(o.snooze_until_ms, o.scheduled_at_ms) BETWEEN $startMs AND $endMs;
                """;
            cmd.Parameters.AddWithValue("$startMs", rangeStartMs);
            cmd.Parameters.AddWithValue("$endMs", rangeEndMs);

            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
            {
                if (!reader.IsDBNull(0))
                {
                    long ms = reader.GetInt64(0);
                    DateOnly d = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(ms, localTz).DateTime);
                    dates.Add(d);
                }
            }

            return dates;
        }, cancellationToken).ConfigureAwait(false);
    }

    public Task<IReadOnlyList<TaskWithTags>> GetTimerTemplatesAsync(CancellationToken cancellationToken = default) =>
        GetTasksAsync(triggerType: TriggerType.Timer, includeArchived: false, cancellationToken: cancellationToken);

    public async Task<IReadOnlyList<OccurrenceWithTask>> GetActiveTimersAsync(CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            var rows = new List<(Occurrence Occ, TaskItem Task)>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = """
                    SELECT
                        o.id, o.task_id, o.scheduled_at_ms, o.state, o.snooze_until_ms, o.nag_count,
                        o.fired_lead_indices_json, o.next_fire_at_ms, o.last_fired_at_ms, o.completed_at_ms,
                        o.updated_at_ms, o.hlc, o.deleted, o.local_seq,
                        t.id, t.title, t.notes, t.trigger_type, t.rrule, t.interval_days, t.timer_minutes,
                        t.due_at_ms, t.time_of_day_minutes, t.timezone, t.lead_reminders_json,
                        t.lunar_month, t.lunar_day, t.lunar_is_leap, t.ack_mode, t.nag_policy_json,
                        t.calendar_mode, t.subtasks_json, t.archived, t.created_at_ms, t.updated_at_ms,
                        t.hlc, t.deleted, t.local_seq
                    FROM occurrences o
                    INNER JOIN tasks t ON t.id = o.task_id
                    WHERE o.deleted = 0 AND t.deleted = 0 AND t.archived = 0 AND t.trigger_type = 'timer'
                      AND o.state IN ('pending', 'fired', 'snoozed', 'missed')
                    ORDER BY COALESCE(o.snooze_until_ms, o.scheduled_at_ms) ASC;
                    """;
                await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    rows.Add((ReadOccurrence(reader, 0), ReadTask(reader, 14)));
                }
            }

            Dictionary<string, List<TagItem>> tagsMap = await LoadTagsByTaskIdsAsync(
                conn, rows.Select(r => r.Task.Id).Distinct(StringComparer.Ordinal).ToList(), cancellationToken).ConfigureAwait(false);

            return (IReadOnlyList<OccurrenceWithTask>)rows.Select(r => new OccurrenceWithTask(
                r.Occ,
                r.Task,
                tagsMap.TryGetValue(r.Task.Id, out List<TagItem>? list) ? list : [])).ToList();
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<IReadOnlyList<OccurrenceWithTask>> GetActiveUpcomingFiresAsync(
        long? maxFireAtMs = null,
        CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            var rows = new List<(Occurrence Occ, TaskItem Task)>();
            await using (var cmd = conn.CreateCommand())
            {
                string extra = maxFireAtMs.HasValue ? "AND o.next_fire_at_ms <= $maxFire" : string.Empty;
                cmd.CommandText = $"""
                    SELECT
                        o.id, o.task_id, o.scheduled_at_ms, o.state, o.snooze_until_ms, o.nag_count,
                        o.fired_lead_indices_json, o.next_fire_at_ms, o.last_fired_at_ms, o.completed_at_ms,
                        o.updated_at_ms, o.hlc, o.deleted, o.local_seq,
                        t.id, t.title, t.notes, t.trigger_type, t.rrule, t.interval_days, t.timer_minutes,
                        t.due_at_ms, t.time_of_day_minutes, t.timezone, t.lead_reminders_json,
                        t.lunar_month, t.lunar_day, t.lunar_is_leap, t.ack_mode, t.nag_policy_json,
                        t.calendar_mode, t.subtasks_json, t.archived, t.created_at_ms, t.updated_at_ms,
                        t.hlc, t.deleted, t.local_seq
                    FROM occurrences o
                    INNER JOIN tasks t ON t.id = o.task_id
                    WHERE o.deleted = 0 AND t.deleted = 0 AND t.archived = 0
                      AND o.next_fire_at_ms IS NOT NULL
                      AND o.state IN ('pending', 'fired', 'snoozed')
                      {extra}
                    ORDER BY o.next_fire_at_ms ASC;
                    """;
                if (maxFireAtMs.HasValue)
                {
                    cmd.Parameters.AddWithValue("$maxFire", maxFireAtMs.Value);
                }

                await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    rows.Add((ReadOccurrence(reader, 0), ReadTask(reader, 14)));
                }
            }

            return (IReadOnlyList<OccurrenceWithTask>)rows
                .Select(r => new OccurrenceWithTask(r.Occ, r.Task, []))
                .ToList();
        }, cancellationToken).ConfigureAwait(false);
    }

    public Task<IReadOnlyList<OccurrenceWithTask>> GetDueForFireAsync(
        long nowMs,
        CancellationToken cancellationToken = default) =>
        GetActiveUpcomingFiresAsync(maxFireAtMs: nowMs, cancellationToken: cancellationToken);

    public async Task<IReadOnlyList<OccurrenceWithTask>> GetMissedSummaryItemsAsync(
        long? nowMs = null,
        string? timezone = null,
        CancellationToken ct = default)
    {
        long now = NowMs(nowMs);
        TimeZoneInfo tz = string.IsNullOrWhiteSpace(timezone)
            ? TimeZoneInfo.Local
            : TimeZoneHelper.ResolveTimeZone(timezone);
        DateOnly localToday = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(now, tz).DateTime);
        (long startOfTodayMs, long endOfTodayInclusiveMs) = TimeZoneHelper.GetLocalDayBoundsMs(localToday, tz);
        long endOfTodayExclusiveMs = endOfTodayInclusiveMs + 1L;

        return await _database.ExecuteReadAsync(async conn =>
        {
            var rows = new List<(Occurrence Occ, TaskItem Task)>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = """
                    SELECT
                        o.id, o.task_id, o.scheduled_at_ms, o.state, o.snooze_until_ms, o.nag_count,
                        o.fired_lead_indices_json, o.next_fire_at_ms, o.last_fired_at_ms, o.completed_at_ms,
                        o.updated_at_ms, o.hlc, o.deleted, o.local_seq,
                        t.id, t.title, t.notes, t.trigger_type, t.rrule, t.interval_days, t.timer_minutes,
                        t.due_at_ms, t.time_of_day_minutes, t.timezone, t.lead_reminders_json,
                        t.lunar_month, t.lunar_day, t.lunar_is_leap, t.ack_mode, t.nag_policy_json,
                        t.calendar_mode, t.subtasks_json, t.archived, t.created_at_ms, t.updated_at_ms,
                        t.hlc, t.deleted, t.local_seq
                    FROM occurrences o
                    INNER JOIN tasks t ON t.id = o.task_id
                    WHERE o.deleted = 0 AND t.deleted = 0 AND t.archived = 0
                      AND o.state NOT IN ('done', 'skipped')
                    ORDER BY COALESCE(o.scheduled_at_ms, 0) ASC, o.id ASC;
                    """;

                await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
                while (await reader.ReadAsync(ct).ConfigureAwait(false))
                {
                    Occurrence occ = ReadOccurrence(reader, 0);
                    TaskItem task = ReadTask(reader, 14);
                    if (AttentionRules.ClassifyWithDayBounds(occ, task, now, startOfTodayMs, endOfTodayExclusiveMs)
                        == AttentionClass.NeedsAttention)
                    {
                        rows.Add((occ, task));
                    }
                }
            }

            if (rows.Count == 0)
            {
                return (IReadOnlyList<OccurrenceWithTask>)[];
            }

            Dictionary<string, List<TagItem>> tagsMap = await LoadTagsByTaskIdsAsync(
                conn,
                rows.Select(r => r.Task.Id).Distinct(StringComparer.Ordinal).ToList(),
                ct).ConfigureAwait(false);

            return (IReadOnlyList<OccurrenceWithTask>)rows
                .Select(r => new OccurrenceWithTask(
                    r.Occ,
                    r.Task,
                    tagsMap.TryGetValue(r.Task.Id, out List<TagItem>? list) ? list : []))
                .ToList();
        }, ct).ConfigureAwait(false);
    }

    public async Task<OccurrenceWithTask?> GetOccurrenceWithTaskAsync(
        string occurrenceId,
        CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT
                    o.id, o.task_id, o.scheduled_at_ms, o.state, o.snooze_until_ms, o.nag_count,
                    o.fired_lead_indices_json, o.next_fire_at_ms, o.last_fired_at_ms, o.completed_at_ms,
                    o.updated_at_ms, o.hlc, o.deleted, o.local_seq,
                    t.id, t.title, t.notes, t.trigger_type, t.rrule, t.interval_days, t.timer_minutes,
                    t.due_at_ms, t.time_of_day_minutes, t.timezone, t.lead_reminders_json,
                    t.lunar_month, t.lunar_day, t.lunar_is_leap, t.ack_mode, t.nag_policy_json,
                    t.calendar_mode, t.subtasks_json, t.archived, t.created_at_ms, t.updated_at_ms,
                    t.hlc, t.deleted, t.local_seq
                FROM occurrences o
                INNER JOIN tasks t ON t.id = o.task_id
                WHERE o.id = $id
                LIMIT 1;
                """;
            cmd.Parameters.AddWithValue("$id", occurrenceId);
            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            if (!await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
            {
                return null;
            }

            Occurrence occ = ReadOccurrence(reader, 0);
            TaskItem task = ReadTask(reader, 14);
            await reader.CloseAsync().ConfigureAwait(false);

            Dictionary<string, List<TagItem>> tagsMap = await LoadTagsByTaskIdsAsync(conn, [task.Id], cancellationToken).ConfigureAwait(false);
            return new OccurrenceWithTask(occ, task, tagsMap.TryGetValue(task.Id, out List<TagItem>? list) ? list : []);
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<IReadOnlyList<Occurrence>> GetOccurrencesForTaskAsync(
        string taskId,
        bool includeDeleted = false,
        CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            var list = new List<Occurrence>();
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = includeDeleted
                ? "SELECT * FROM occurrences WHERE task_id = $taskId ORDER BY scheduled_at_ms ASC;"
                : "SELECT * FROM occurrences WHERE task_id = $taskId AND deleted = 0 ORDER BY scheduled_at_ms ASC;";
            cmd.Parameters.AddWithValue("$taskId", taskId);
            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
            {
                list.Add(ReadOccurrence(reader));
            }

            return (IReadOnlyList<Occurrence>)list;
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<IReadOnlyList<ActionLog>> GetActionLogsForOccurrenceAsync(
        string occurrenceId,
        CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            var list = new List<ActionLog>();
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT id, occurrence_id, task_id, action, device_id, at_ms, payload_json, local_seq
                FROM action_logs
                WHERE occurrence_id = $occId
                ORDER BY at_ms ASC, local_seq ASC;
                """;
            cmd.Parameters.AddWithValue("$occId", occurrenceId);
            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
            {
                list.Add(new ActionLog
                {
                    Id = reader.GetString(0),
                    OccurrenceId = reader.GetString(1),
                    TaskId = reader.GetString(2),
                    Action = EnumWireExtensions.ParseActionLogType(reader.GetString(3)),
                    DeviceId = reader.GetString(4),
                    AtMs = reader.GetInt64(5),
                    PayloadJson = reader.IsDBNull(6) ? null : reader.GetString(6),
                    LocalSeq = reader.GetInt64(7)
                });
            }

            return (IReadOnlyList<ActionLog>)list;
        }, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>
    /// F-02 / I-04: Returns the most recent action logs across all occurrences of a task for the detail history timeline.
    /// </summary>
    public async Task<IReadOnlyList<ActionLog>> GetActionLogsForTaskAsync(
        string taskId,
        int limit = 25,
        CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            var list = new List<ActionLog>();
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT id, occurrence_id, task_id, action, device_id, at_ms, payload_json, local_seq
                FROM action_logs
                WHERE task_id = $taskId
                ORDER BY at_ms DESC, local_seq DESC
                LIMIT $limit;
                """;
            cmd.Parameters.AddWithValue("$taskId", taskId);
            cmd.Parameters.AddWithValue("$limit", Math.Max(1, limit));
            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
            {
                list.Add(new ActionLog
                {
                    Id = reader.GetString(0),
                    OccurrenceId = reader.GetString(1),
                    TaskId = reader.GetString(2),
                    Action = EnumWireExtensions.ParseActionLogType(reader.GetString(3)),
                    DeviceId = reader.GetString(4),
                    AtMs = reader.GetInt64(5),
                    PayloadJson = reader.IsDBNull(6) ? null : reader.GetString(6),
                    LocalSeq = reader.GetInt64(7)
                });
            }

            return (IReadOnlyList<ActionLog>)list;
        }, cancellationToken).ConfigureAwait(false);
    }

}
