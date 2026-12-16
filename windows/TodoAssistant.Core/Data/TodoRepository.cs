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

public sealed class DataChangedEventArgs(
    bool isRemoteMerge = false,
    string? originDeviceId = null,
    IReadOnlyList<string>? cancelledOccurrenceIds = null) : EventArgs
{
    public bool IsRemoteMerge { get; } = isRemoteMerge;
    public string? OriginDeviceId { get; } = originDeviceId;
    public IReadOnlyList<string> CancelledOccurrenceIds { get; } = cancelledOccurrenceIds ?? [];
}

public sealed record MergeRemoteResult(
    long PreMergeSeq,
    long PostMergeSeq,
    string PostMergeDigest,
    int AppliedCount,
    IReadOnlyList<string> CancelledOccurrenceIds);

public sealed record OccurrenceActionResult(
    Occurrence UpdatedOccurrence,
    Occurrence? NextIntervalOccurrence = null,
    UndoToken? UndoToken = null);

public sealed record TodayViewData(
    IReadOnlyList<OccurrenceWithTask> ActiveTimers,
    IReadOnlyList<OccurrenceWithTask> Overdue,
    IReadOnlyList<OccurrenceWithTask> TodayActive,
    IReadOnlyList<OccurrenceWithTask> TodayCompleted,
    IReadOnlyList<OccurrenceWithTask> InboxPending);

/// <summary>
/// SQLite repository with atomic transactions, monotonic local_seq, canonical HLC stamping,
/// deterministic recurrence window expansion, reminder state transitions, and M2 LWW sync merge.
/// </summary>
public sealed partial class TodoRepository
{
    private const long DayMs = 86_400_000L;

    private readonly AppDatabase _database;
    private readonly HlcClock _hlc;
    private readonly UuidV7Generator _uuid;
    private readonly HolidayCalendar _holidays;
    private readonly TimeProvider _timeProvider;

    public event EventHandler? DataChanged;
    public event EventHandler<DataChangedEventArgs>? SyncDataChanged;

    public HlcClock Clock => _hlc;
    public AppDatabase Database => _database;

    public TodoRepository(
        AppDatabase database,
        HlcClock hlc,
        UuidV7Generator? uuid = null,
        HolidayCalendar? holidays = null,
        TimeProvider? timeProvider = null)
    {
        _database = database ?? throw new ArgumentNullException(nameof(database));
        _hlc = hlc ?? throw new ArgumentNullException(nameof(hlc));
        _uuid = uuid ?? UuidV7Generator.Shared;
        _holidays = holidays ?? HolidayCalendar.Default;
        _timeProvider = timeProvider ?? TimeProvider.System;
    }

    public async Task InitializeAsync(CancellationToken cancellationToken = default)
    {
        await _database.InitializeAsync(cancellationToken).ConfigureAwait(false);
        string? maxHlc = await _database.GetMaxHlcAsync(cancellationToken).ConfigureAwait(false);
        _hlc.SeedFromExisting(maxHlc);
    }

    private long NowMs(long? explicitNowMs) =>
        explicitNowMs ?? _timeProvider.GetUtcNow().ToUnixTimeMilliseconds();

    private void RaiseDataChanged(DataChangedEventArgs? args = null)
    {
        DataChangedEventArgs effective = args ?? new DataChangedEventArgs(
            isRemoteMerge: false,
            originDeviceId: _hlc.DeviceId,
            cancelledOccurrenceIds: null);
        DataChanged?.Invoke(this, effective);
        SyncDataChanged?.Invoke(this, effective);
    }


    private async Task InsertActionLogInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string occurrenceId,
        string taskId,
        ActionLogType action,
        long atMs,
        string? payloadJson,
        CancellationToken ct)
    {
        long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = """
            INSERT INTO action_logs (id, occurrence_id, task_id, action, device_id, at_ms, payload_json, local_seq)
            VALUES ($id, $occId, $taskId, $action, $deviceId, $atMs, $payload, $seq);
            """;
        cmd.Parameters.AddWithValue("$id", _uuid.NextString());
        cmd.Parameters.AddWithValue("$occId", occurrenceId);
        cmd.Parameters.AddWithValue("$taskId", taskId);
        cmd.Parameters.AddWithValue("$action", action.ToWireString());
        cmd.Parameters.AddWithValue("$deviceId", _hlc.DeviceId);
        cmd.Parameters.AddWithValue("$atMs", atMs);
        cmd.Parameters.AddWithValue("$payload", (object?)payloadJson ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$seq", seq);
        await cmd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
    }

    private static async Task<bool> OccurrenceExistsInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string occurrenceId,
        CancellationToken ct)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = "SELECT 1 FROM occurrences WHERE id = $id LIMIT 1;";
        cmd.Parameters.AddWithValue("$id", occurrenceId);
        return await cmd.ExecuteScalarAsync(ct).ConfigureAwait(false) is not null;
    }

    private static async Task<bool> TaskHasAnyOccurrenceInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string taskId,
        CancellationToken ct)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = "SELECT 1 FROM occurrences WHERE task_id = $taskId AND deleted = 0 LIMIT 1;";
        cmd.Parameters.AddWithValue("$taskId", taskId);
        return await cmd.ExecuteScalarAsync(ct).ConfigureAwait(false) is not null;
    }

    private static async Task<bool> TaskHasActiveOccurrenceInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string taskId,
        CancellationToken ct)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = """
            SELECT 1 FROM occurrences
            WHERE task_id = $taskId AND deleted = 0 AND state IN ('pending', 'fired', 'snoozed')
            LIMIT 1;
            """;
        cmd.Parameters.AddWithValue("$taskId", taskId);
        return await cmd.ExecuteScalarAsync(ct).ConfigureAwait(false) is not null;
    }

    private static async Task<List<string>> GetActiveOccurrenceIdsForTaskInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string taskId,
        CancellationToken ct)
    {
        var ids = new List<string>();
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = "SELECT id FROM occurrences WHERE task_id = $taskId AND deleted = 0;";
        cmd.Parameters.AddWithValue("$taskId", taskId);
        await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
        while (await reader.ReadAsync(ct).ConfigureAwait(false))
        {
            ids.Add(reader.GetString(0));
        }

        return ids;
    }

    private static async Task<(Occurrence Occ, TaskItem Task)> GetOccurrenceAndTaskRequiredInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string occurrenceId,
        CancellationToken ct)
    {
        Occurrence occ = await GetOccurrenceByIdInTxAsync(conn, tx, occurrenceId, ct).ConfigureAwait(false)
            ?? throw new KeyNotFoundException($"Occurrence '{occurrenceId}' not found.");
        TaskItem task = await GetTaskByIdInTxAsync(conn, tx, occ.TaskId, includeDeleted: true, ct).ConfigureAwait(false)
            ?? throw new KeyNotFoundException($"Task '{occ.TaskId}' not found.");
        return (occ, task);
    }

    private static async Task<TaskItem?> GetTaskByIdInTxAsync(
        SqliteConnection conn,
        SqliteTransaction? tx,
        string taskId,
        bool includeDeleted,
        CancellationToken ct)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = includeDeleted
            ? "SELECT * FROM tasks WHERE id = $id LIMIT 1;"
            : "SELECT * FROM tasks WHERE id = $id AND deleted = 0 LIMIT 1;";
        cmd.Parameters.AddWithValue("$id", taskId);
        await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
        return await reader.ReadAsync(ct).ConfigureAwait(false) ? ReadTask(reader) : null;
    }

    private static async Task<Occurrence?> GetOccurrenceByIdInTxAsync(
        SqliteConnection conn,
        SqliteTransaction? tx,
        string occurrenceId,
        CancellationToken ct)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = "SELECT * FROM occurrences WHERE id = $id LIMIT 1;";
        cmd.Parameters.AddWithValue("$id", occurrenceId);
        await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
        return await reader.ReadAsync(ct).ConfigureAwait(false) ? ReadOccurrence(reader) : null;
    }

    private static async Task InsertTaskRowAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        TaskItem task,
        CancellationToken ct)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = """
            INSERT INTO tasks (
                id, title, notes, trigger_type, rrule, interval_days, timer_minutes,
                due_at_ms, time_of_day_minutes, timezone, lead_reminders_json,
                lunar_month, lunar_day, lunar_is_leap, ack_mode, nag_policy_json,
                calendar_mode, subtasks_json, archived, created_at_ms, updated_at_ms,
                hlc, deleted, local_seq
            ) VALUES (
                $id, $title, $notes, $trigger_type, $rrule, $interval_days, $timer_minutes,
                $due_at_ms, $time_of_day_minutes, $timezone, $lead_reminders_json,
                $lunar_month, $lunar_day, $lunar_is_leap, $ack_mode, $nag_policy_json,
                $calendar_mode, $subtasks_json, $archived, $created_at_ms, $updated_at_ms,
                $hlc, $deleted, $local_seq
            );
            """;
        BindTaskParameters(cmd, task);
        await cmd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
    }

    private static async Task UpdateTaskRowAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        TaskItem task,
        CancellationToken ct)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = """
            UPDATE tasks SET
                title = $title,
                notes = $notes,
                trigger_type = $trigger_type,
                rrule = $rrule,
                interval_days = $interval_days,
                timer_minutes = $timer_minutes,
                due_at_ms = $due_at_ms,
                time_of_day_minutes = $time_of_day_minutes,
                timezone = $timezone,
                lead_reminders_json = $lead_reminders_json,
                lunar_month = $lunar_month,
                lunar_day = $lunar_day,
                lunar_is_leap = $lunar_is_leap,
                ack_mode = $ack_mode,
                nag_policy_json = $nag_policy_json,
                calendar_mode = $calendar_mode,
                subtasks_json = $subtasks_json,
                archived = $archived,
                updated_at_ms = $updated_at_ms,
                hlc = $hlc,
                deleted = $deleted,
                local_seq = $local_seq
            WHERE id = $id;
            """;
        BindTaskParameters(cmd, task);
        await cmd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
    }

    private static void BindTaskParameters(SqliteCommand cmd, TaskItem t)
    {
        cmd.Parameters.AddWithValue("$id", t.Id);
        cmd.Parameters.AddWithValue("$title", t.Title);
        cmd.Parameters.AddWithValue("$notes", t.Notes);
        cmd.Parameters.AddWithValue("$trigger_type", t.TriggerType.ToWireString());
        cmd.Parameters.AddWithValue("$rrule", (object?)t.RRule ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$interval_days", (object?)t.IntervalDays ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$timer_minutes", (object?)t.TimerMinutes ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$due_at_ms", (object?)t.DueAtMs ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$time_of_day_minutes", (object?)t.TimeOfDayMinutes ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$timezone", t.Timezone);
        cmd.Parameters.AddWithValue("$lead_reminders_json", t.LeadRemindersJson);
        cmd.Parameters.AddWithValue("$lunar_month", (object?)t.LunarMonth ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$lunar_day", (object?)t.LunarDay ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$lunar_is_leap", t.LunarIsLeap ? 1 : 0);
        cmd.Parameters.AddWithValue("$ack_mode", t.AckMode.ToWireString());
        cmd.Parameters.AddWithValue("$nag_policy_json", t.NagPolicyJson);
        cmd.Parameters.AddWithValue("$calendar_mode", t.CalendarMode.ToWireString());
        cmd.Parameters.AddWithValue("$subtasks_json", t.SubtasksJson);
        cmd.Parameters.AddWithValue("$archived", t.Archived ? 1 : 0);
        cmd.Parameters.AddWithValue("$created_at_ms", t.CreatedAtMs);
        cmd.Parameters.AddWithValue("$updated_at_ms", t.UpdatedAtMs);
        cmd.Parameters.AddWithValue("$hlc", t.Hlc);
        cmd.Parameters.AddWithValue("$deleted", t.Deleted ? 1 : 0);
        cmd.Parameters.AddWithValue("$local_seq", t.LocalSeq);
    }

    private static async Task InsertOccurrenceRowAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        Occurrence occ,
        CancellationToken ct)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = """
            INSERT INTO occurrences (
                id, task_id, scheduled_at_ms, state, snooze_until_ms, nag_count,
                fired_lead_indices_json, next_fire_at_ms, last_fired_at_ms,
                completed_at_ms, updated_at_ms, hlc, deleted, local_seq
            ) VALUES (
                $id, $task_id, $scheduled_at_ms, $state, $snooze_until_ms, $nag_count,
                $fired_lead_indices_json, $next_fire_at_ms, $last_fired_at_ms,
                $completed_at_ms, $updated_at_ms, $hlc, $deleted, $local_seq
            );
            """;
        BindOccurrenceParameters(cmd, occ);
        await cmd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
    }

    private static async Task UpdateOccurrenceRowAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        Occurrence occ,
        CancellationToken ct)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = """
            UPDATE occurrences SET
                scheduled_at_ms = $scheduled_at_ms,
                state = $state,
                snooze_until_ms = $snooze_until_ms,
                nag_count = $nag_count,
                fired_lead_indices_json = $fired_lead_indices_json,
                next_fire_at_ms = $next_fire_at_ms,
                last_fired_at_ms = $last_fired_at_ms,
                completed_at_ms = $completed_at_ms,
                updated_at_ms = $updated_at_ms,
                hlc = $hlc,
                deleted = $deleted,
                local_seq = $local_seq
            WHERE id = $id;
            """;
        BindOccurrenceParameters(cmd, occ);
        await cmd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
    }

    private static void BindOccurrenceParameters(SqliteCommand cmd, Occurrence o)
    {
        cmd.Parameters.AddWithValue("$id", o.Id);
        cmd.Parameters.AddWithValue("$task_id", o.TaskId);
        cmd.Parameters.AddWithValue("$scheduled_at_ms", (object?)o.ScheduledAtMs ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$state", o.State.ToWireString());
        cmd.Parameters.AddWithValue("$snooze_until_ms", (object?)o.SnoozeUntilMs ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$nag_count", o.NagCount);
        cmd.Parameters.AddWithValue("$fired_lead_indices_json", o.FiredLeadIndicesJson);
        cmd.Parameters.AddWithValue("$next_fire_at_ms", (object?)o.NextFireAtMs ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$last_fired_at_ms", (object?)o.LastFiredAtMs ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$completed_at_ms", (object?)o.CompletedAtMs ?? DBNull.Value);
        cmd.Parameters.AddWithValue("$updated_at_ms", o.UpdatedAtMs);
        cmd.Parameters.AddWithValue("$hlc", o.Hlc);
        cmd.Parameters.AddWithValue("$deleted", o.Deleted ? 1 : 0);
        cmd.Parameters.AddWithValue("$local_seq", o.LocalSeq);
    }

    private static async Task<Dictionary<string, List<TagItem>>> LoadTagsByTaskIdsAsync(
        SqliteConnection conn,
        IReadOnlyList<string> taskIds,
        CancellationToken ct)
    {
        var map = new Dictionary<string, List<TagItem>>(StringComparer.Ordinal);
        if (taskIds.Count == 0)
        {
            return map;
        }

        await using var cmd = conn.CreateCommand();
        var paramNames = new List<string>(taskIds.Count);
        for (int i = 0; i < taskIds.Count; i++)
        {
            string p = $"$t{i}";
            paramNames.Add(p);
            cmd.Parameters.AddWithValue(p, taskIds[i]);
        }

        cmd.CommandText = $"""
            SELECT tt.task_id, tg.id, tg.name, tg.color_hex, tg.hlc, tg.deleted, tg.local_seq
            FROM task_tags tt
            INNER JOIN tags tg ON tg.id = tt.tag_id
            WHERE tt.deleted = 0 AND tg.deleted = 0
              AND tt.task_id IN ({string.Join(",", paramNames)})
            ORDER BY tg.name COLLATE NOCASE ASC;
            """;

        await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
        while (await reader.ReadAsync(ct).ConfigureAwait(false))
        {
            string taskId = reader.GetString(0);
            TagItem tag = ReadTag(reader, 1);
            if (!map.TryGetValue(taskId, out List<TagItem>? list))
            {
                list = [];
                map[taskId] = list;
            }

            list.Add(tag);
        }

        return map;
    }

    private static async Task<Dictionary<string, Occurrence>> LoadNextActiveOccurrenceByTaskIdsAsync(
        SqliteConnection conn,
        IReadOnlyList<string> taskIds,
        CancellationToken ct)
    {
        var map = new Dictionary<string, Occurrence>(StringComparer.Ordinal);
        if (taskIds.Count == 0)
        {
            return map;
        }

        await using var cmd = conn.CreateCommand();
        var paramNames = new List<string>(taskIds.Count);
        for (int i = 0; i < taskIds.Count; i++)
        {
            string p = $"$t{i}";
            paramNames.Add(p);
            cmd.Parameters.AddWithValue(p, taskIds[i]);
        }

        cmd.CommandText = $"""
            SELECT * FROM occurrences
            WHERE deleted = 0
              AND state IN ('pending', 'fired', 'snoozed', 'missed')
              AND task_id IN ({string.Join(",", paramNames)})
            ORDER BY COALESCE(snooze_until_ms, scheduled_at_ms, 9223372036854775807) ASC;
            """;

        await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
        while (await reader.ReadAsync(ct).ConfigureAwait(false))
        {
            Occurrence occ = ReadOccurrence(reader);
            map.TryAdd(occ.TaskId, occ);
        }

        return map;
    }

    private static TaskItem ReadTask(SqliteDataReader r, int offset = 0) => new()
    {
        Id = r.GetString(offset + 0),
        Title = r.GetString(offset + 1),
        Notes = r.GetString(offset + 2),
        TriggerType = EnumWireExtensions.ParseTriggerType(r.GetString(offset + 3)),
        RRule = r.IsDBNull(offset + 4) ? null : r.GetString(offset + 4),
        IntervalDays = r.IsDBNull(offset + 5) ? null : r.GetInt32(offset + 5),
        TimerMinutes = r.IsDBNull(offset + 6) ? null : r.GetInt32(offset + 6),
        DueAtMs = r.IsDBNull(offset + 7) ? null : r.GetInt64(offset + 7),
        TimeOfDayMinutes = r.IsDBNull(offset + 8) ? null : r.GetInt32(offset + 8),
        Timezone = r.GetString(offset + 9),
        LeadRemindersJson = r.GetString(offset + 10),
        LunarMonth = r.IsDBNull(offset + 11) ? null : r.GetInt32(offset + 11),
        LunarDay = r.IsDBNull(offset + 12) ? null : r.GetInt32(offset + 12),
        LunarIsLeap = r.GetInt64(offset + 13) != 0,
        AckMode = EnumWireExtensions.ParseAckMode(r.GetString(offset + 14)),
        NagPolicyJson = r.GetString(offset + 15),
        CalendarMode = EnumWireExtensions.ParseCalendarMode(r.GetString(offset + 16)),
        SubtasksJson = r.GetString(offset + 17),
        Archived = r.GetInt64(offset + 18) != 0,
        CreatedAtMs = r.GetInt64(offset + 19),
        UpdatedAtMs = r.GetInt64(offset + 20),
        Hlc = r.GetString(offset + 21),
        Deleted = r.GetInt64(offset + 22) != 0,
        LocalSeq = r.GetInt64(offset + 23)
    };

    private static Occurrence ReadOccurrence(SqliteDataReader r, int offset = 0) => new()
    {
        Id = r.GetString(offset + 0),
        TaskId = r.GetString(offset + 1),
        ScheduledAtMs = r.IsDBNull(offset + 2) ? null : r.GetInt64(offset + 2),
        State = EnumWireExtensions.ParseOccurrenceState(r.GetString(offset + 3)),
        SnoozeUntilMs = r.IsDBNull(offset + 4) ? null : r.GetInt64(offset + 4),
        NagCount = r.GetInt32(offset + 5),
        FiredLeadIndicesJson = r.GetString(offset + 6),
        NextFireAtMs = r.IsDBNull(offset + 7) ? null : r.GetInt64(offset + 7),
        LastFiredAtMs = r.IsDBNull(offset + 8) ? null : r.GetInt64(offset + 8),
        CompletedAtMs = r.IsDBNull(offset + 9) ? null : r.GetInt64(offset + 9),
        UpdatedAtMs = r.GetInt64(offset + 10),
        Hlc = r.GetString(offset + 11),
        Deleted = r.GetInt64(offset + 12) != 0,
        LocalSeq = r.GetInt64(offset + 13)
    };

    private static TagItem ReadTag(SqliteDataReader r, int offset = 0) => new()
    {
        Id = r.GetString(offset + 0),
        Name = r.GetString(offset + 1),
        ColorHex = r.GetString(offset + 2),
        Hlc = r.GetString(offset + 3),
        Deleted = r.GetInt64(offset + 4) != 0,
        LocalSeq = r.GetInt64(offset + 5)
    };
}
