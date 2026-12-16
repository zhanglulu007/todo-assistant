using System.Text.Json;
using System.Text.RegularExpressions;
using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Sync;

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
    Occurrence? NextIntervalOccurrence = null);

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

    // =========================================================================
    // Tasks CRUD
    // =========================================================================

    public async Task<TaskItem> CreateTaskAsync(
        TaskItem task,
        IReadOnlyList<string>? tagIds = null,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(task);
        string title = task.Title?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(title))
        {
            throw new ArgumentException("Task title cannot be empty.", nameof(task));
        }

        long now = NowMs(nowMs);
        NormalizeTaskForSave(task, title);

        if (string.IsNullOrWhiteSpace(task.Id))
        {
            task.Id = _uuid.NextString();
        }

        task.CreatedAtMs = task.CreatedAtMs > 0 ? task.CreatedAtMs : now;
        task.UpdatedAtMs = now;
        task.Deleted = false;

        await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            task.Hlc = _hlc.Tick(now);
            task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            await InsertTaskRowAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);

            if (tagIds is not null && tagIds.Count > 0)
            {
                await ReconcileTaskTagsInTxAsync(conn, tx, task.Id, tagIds, now, cancellationToken).ConfigureAwait(false);
            }

            if (!task.Archived)
            {
                await EnsureInitialOccurrencesInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);
            }
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged();
        return task;
    }

    public async Task<TaskItem> UpdateTaskAsync(
        TaskItem task,
        IReadOnlyList<string>? tagIds = null,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(task);
        if (string.IsNullOrWhiteSpace(task.Id))
        {
            throw new ArgumentException("Task Id is required for update.", nameof(task));
        }

        string title = task.Title?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(title))
        {
            throw new ArgumentException("Task title cannot be empty.", nameof(task));
        }

        long now = NowMs(nowMs);
        NormalizeTaskForSave(task, title);
        task.UpdatedAtMs = now;

        var cancelledIds = new List<string>();
        await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            TaskItem? previous = await GetTaskByIdInTxAsync(conn, tx, task.Id, includeDeleted: true, cancellationToken).ConfigureAwait(false);
            bool scheduleChanged = previous is null || HasScheduleDefinitionChanged(previous, task);

            task.Hlc = _hlc.Tick(now);
            task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            await UpdateTaskRowAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);

            if (tagIds is not null)
            {
                await ReconcileTaskTagsInTxAsync(conn, tx, task.Id, tagIds, now, cancellationToken).ConfigureAwait(false);
            }

            if (task.Archived)
            {
                List<string> cleared = await ClearFutureFiresForTaskInTxAsync(conn, tx, task.Id, now, cancellationToken).ConfigureAwait(false);
                cancelledIds.AddRange(cleared);
            }
            else if (!task.Deleted)
            {
                if (previous is not null && previous.Archived)
                {
                    await RestoreOccurrencesOnUnarchiveInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);
                }

                if (scheduleChanged)
                {
                    await ReconcileOccurrencesAfterTaskEditInTxAsync(conn, tx, task, now, cancelledIds, cancellationToken).ConfigureAwait(false);
                }
            }
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged(new DataChangedEventArgs(
            isRemoteMerge: false,
            originDeviceId: _hlc.DeviceId,
            cancelledOccurrenceIds: cancelledIds));
        return task;
    }

    public async Task SoftDeleteTaskAsync(
        string taskId,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(taskId);
        long now = NowMs(nowMs);

        var cancelledIds = new List<string>();
        await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            string hlc = _hlc.Tick(now);
            long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            await using (var cmd = conn.CreateCommand())
            {
                cmd.Transaction = tx;
                cmd.CommandText = """
                    UPDATE tasks
                    SET deleted = 1, updated_at_ms = $now, hlc = $hlc, local_seq = $seq
                    WHERE id = $id;
                    """;
                cmd.Parameters.AddWithValue("$now", now);
                cmd.Parameters.AddWithValue("$hlc", hlc);
                cmd.Parameters.AddWithValue("$seq", seq);
                cmd.Parameters.AddWithValue("$id", taskId);
                await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }

            // Soft-delete non-deleted occurrences of this task individually so each row receives unique monotonic seq/hlc.
            List<string> occIds = await GetActiveOccurrenceIdsForTaskInTxAsync(conn, tx, taskId, cancellationToken).ConfigureAwait(false);
            cancelledIds.AddRange(occIds);
            foreach (string occId in occIds)
            {
                string occHlc = _hlc.Tick(now);
                long occSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await using var cmd = conn.CreateCommand();
                cmd.Transaction = tx;
                cmd.CommandText = """
                    UPDATE occurrences
                    SET deleted = 1, next_fire_at_ms = NULL, updated_at_ms = $now, hlc = $hlc, local_seq = $seq
                    WHERE id = $id;
                    """;
                cmd.Parameters.AddWithValue("$now", now);
                cmd.Parameters.AddWithValue("$hlc", occHlc);
                cmd.Parameters.AddWithValue("$seq", occSeq);
                cmd.Parameters.AddWithValue("$id", occId);
                await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }

            // Soft-delete task_tags
            await ReconcileTaskTagsInTxAsync(conn, tx, taskId, [], now, cancellationToken).ConfigureAwait(false);
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged(new DataChangedEventArgs(
            isRemoteMerge: false,
            originDeviceId: _hlc.DeviceId,
            cancelledOccurrenceIds: cancelledIds));
    }

    /// <summary>
    /// I-09a: Resurrects a soft-deleted task (and its soft-deleted non-terminal occurrences + optional tags)
    /// using monotonic HLC so LWW sync converges cleanly after Undo.
    /// </summary>
    public async Task<TaskItem?> RestoreDeletedTaskAsync(
        string taskId,
        IReadOnlyList<string>? tagIds = null,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(taskId);
        long now = NowMs(nowMs);

        TaskItem? restored = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, taskId, includeDeleted: true, cancellationToken).ConfigureAwait(false);
            if (task is null)
            {
                return null;
            }

            if (task.Deleted)
            {
                task.Deleted = false;
                task.UpdatedAtMs = now;
                task.Hlc = _hlc.Tick(now);
                task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await UpsertTaskVerbatimInTxAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);
            }

            // Resurrect soft-deleted non-terminal occurrences and recompute NextFireAtMs.
            var deletedOccs = new List<Occurrence>();
            await using (var sel = conn.CreateCommand())
            {
                sel.Transaction = tx;
                sel.CommandText = """
                    SELECT * FROM occurrences
                    WHERE task_id = $taskId AND deleted = 1 AND state IN ('pending', 'fired', 'snoozed', 'missed');
                    """;
                sel.Parameters.AddWithValue("$taskId", taskId);
                await using var reader = await sel.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    deletedOccs.Add(ReadOccurrence(reader));
                }
            }

            foreach (Occurrence occ in deletedOccs)
            {
                occ.Deleted = false;
                occ.UpdatedAtMs = now;
                occ.NextFireAtMs = occ.State switch
                {
                    OccurrenceState.Snoozed when occ.SnoozeUntilMs.HasValue => occ.SnoozeUntilMs.Value,
                    OccurrenceState.Pending => ReminderStateMachine.ComputeInitialNextFireAt(task, occ.ScheduledAtMs, now, occ.GetFiredLeadIndices()),
                    OccurrenceState.Fired when task.AckMode != AckMode.Notify => now + Math.Max(1, task.GetNagPolicy().IntervalMinutes) * 60_000L,
                    _ => null
                };
                occ.Hlc = _hlc.Tick(now);
                occ.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await UpdateOccurrenceRowAsync(conn, tx, occ, cancellationToken).ConfigureAwait(false);
            }

            if (deletedOccs.Count == 0 && !task.Archived)
            {
                await EnsureInitialOccurrencesInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);
            }

            if (tagIds is { Count: > 0 })
            {
                await ReconcileTaskTagsInTxAsync(conn, tx, taskId, tagIds, now, cancellationToken).ConfigureAwait(false);
            }

            return task;
        }, cancellationToken).ConfigureAwait(false);

        if (restored is not null)
        {
            RaiseDataChanged();
        }

        return restored;
    }

    public async Task SetTaskArchivedAsync(
        string taskId,
        bool archived,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(taskId);
        long now = NowMs(nowMs);

        var cancelledIds = new List<string>();
        await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
            if (task is null)
            {
                return;
            }

            task.Archived = archived;
            task.UpdatedAtMs = now;
            task.Hlc = _hlc.Tick(now);
            task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            await UpdateTaskRowAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);

            if (archived)
            {
                List<string> cleared = await ClearFutureFiresForTaskInTxAsync(conn, tx, taskId, now, cancellationToken).ConfigureAwait(false);
                cancelledIds.AddRange(cleared);
            }
            else
            {
                // S-03 (1): Restore NextFireAtMs on existing non-terminal occurrences before ensuring initial ones.
                await RestoreOccurrencesOnUnarchiveInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);
                await EnsureInitialOccurrencesInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);
            }
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged(new DataChangedEventArgs(
            isRemoteMerge: false,
            originDeviceId: _hlc.DeviceId,
            cancelledOccurrenceIds: cancelledIds));
    }

    public async Task<TaskItem?> GetTaskByIdAsync(
        string taskId,
        bool includeDeleted = false,
        CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(
            conn => GetTaskByIdInTxAsync(conn, null, taskId, includeDeleted, cancellationToken),
            cancellationToken).ConfigureAwait(false);
    }

    public async Task<TaskItem> ToggleSubtaskAsync(
        string taskId,
        string subtaskId,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(taskId);
        ArgumentException.ThrowIfNullOrWhiteSpace(subtaskId);
        long now = NowMs(nowMs);

        TaskItem updated = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            TaskItem task = await GetTaskByIdInTxAsync(conn, tx, taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false)
                ?? throw new KeyNotFoundException($"Task '{taskId}' not found.");

            var list = task.GetSubtasks().ToList();
            int index = list.FindIndex(s => string.Equals(s.Id, subtaskId, StringComparison.Ordinal));
            if (index >= 0)
            {
                list[index] = list[index] with { Done = !list[index].Done };
                task.SetSubtasks(list);
                task.UpdatedAtMs = now;
                task.Hlc = _hlc.Tick(now);
                task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await UpdateTaskRowAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);
            }

            return task;
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged();
        return updated;
    }

    public async Task<TaskItem> UpdateSubtasksAsync(
        string taskId,
        IReadOnlyList<SubtaskItem> subtasks,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(taskId);
        ArgumentNullException.ThrowIfNull(subtasks);
        long now = NowMs(nowMs);

        TaskItem updated = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            TaskItem task = await GetTaskByIdInTxAsync(conn, tx, taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false)
                ?? throw new KeyNotFoundException($"Task '{taskId}' not found.");

            task.SetSubtasks(subtasks);
            task.UpdatedAtMs = now;
            task.Hlc = _hlc.Tick(now);
            task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
            await UpdateTaskRowAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);
            return task;
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged();
        return updated;
    }

    // =========================================================================
    // Tags CRUD
    // =========================================================================

    public async Task<IReadOnlyList<TagItem>> GetTagsAsync(CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            var list = new List<TagItem>();
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT id, name, color_hex, hlc, deleted, local_seq
                FROM tags
                WHERE deleted = 0
                ORDER BY name COLLATE NOCASE ASC;
                """;
            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
            {
                list.Add(ReadTag(reader));
            }

            return (IReadOnlyList<TagItem>)list;
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<TagItem> CreateOrGetTagAsync(
        string name,
        string? colorHex = null,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        string trimmed = name?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(trimmed))
        {
            throw new ArgumentException("Tag name cannot be empty.", nameof(name));
        }

        long now = NowMs(nowMs);

        TagItem result = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            // U-07 / N-16: When colorHex is omitted, pick the least-used color from the 8-color iOS palette.
            string color;
            if (!string.IsNullOrWhiteSpace(colorHex))
            {
                color = colorHex.Trim();
            }
            else
            {
                var existingColors = new List<string>();
                await using (var colCmd = conn.CreateCommand())
                {
                    colCmd.Transaction = tx;
                    colCmd.CommandText = "SELECT color_hex FROM tags WHERE deleted = 0;";
                    await using var colReader = await colCmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                    while (await colReader.ReadAsync(cancellationToken).ConfigureAwait(false))
                    {
                        existingColors.Add(colReader.GetString(0));
                    }
                }

                color = TagPalette.PickLeastUsedColor(existingColors);
            }
            await using (var findCmd = conn.CreateCommand())
            {
                findCmd.Transaction = tx;
                findCmd.CommandText = """
                    SELECT id, name, color_hex, hlc, deleted, local_seq
                    FROM tags
                    WHERE name = $name
                    ORDER BY deleted ASC
                    LIMIT 1;
                    """;
                findCmd.Parameters.AddWithValue("$name", trimmed);
                await using var reader = await findCmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                if (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    TagItem existing = ReadTag(reader);
                    if (!existing.Deleted)
                    {
                        return existing;
                    }

                    // Revive previously soft-deleted tag.
                    existing.Deleted = false;
                    existing.ColorHex = color;
                    existing.Hlc = _hlc.Tick(now);
                    existing.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                    await reader.CloseAsync().ConfigureAwait(false);

                    await using var reviveCmd = conn.CreateCommand();
                    reviveCmd.Transaction = tx;
                    reviveCmd.CommandText = """
                        UPDATE tags
                        SET deleted = 0, color_hex = $color, hlc = $hlc, local_seq = $seq
                        WHERE id = $id;
                        """;
                    reviveCmd.Parameters.AddWithValue("$color", existing.ColorHex);
                    reviveCmd.Parameters.AddWithValue("$hlc", existing.Hlc);
                    reviveCmd.Parameters.AddWithValue("$seq", existing.LocalSeq);
                    reviveCmd.Parameters.AddWithValue("$id", existing.Id);
                    await reviveCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
                    return existing;
                }
            }

            var tag = new TagItem
            {
                Id = _uuid.NextString(),
                Name = trimmed,
                ColorHex = color,
                Hlc = _hlc.Tick(now),
                Deleted = false,
                LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false)
            };

            await using var insertCmd = conn.CreateCommand();
            insertCmd.Transaction = tx;
            insertCmd.CommandText = """
                INSERT INTO tags (id, name, color_hex, hlc, deleted, local_seq)
                VALUES ($id, $name, $color, $hlc, 0, $seq);
                """;
            insertCmd.Parameters.AddWithValue("$id", tag.Id);
            insertCmd.Parameters.AddWithValue("$name", tag.Name);
            insertCmd.Parameters.AddWithValue("$color", tag.ColorHex);
            insertCmd.Parameters.AddWithValue("$hlc", tag.Hlc);
            insertCmd.Parameters.AddWithValue("$seq", tag.LocalSeq);
            await insertCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);

            return tag;
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged();
        return result;
    }

    public async Task SoftDeleteTagAsync(
        string tagId,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(tagId);
        long now = NowMs(nowMs);

        await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            string hlc = _hlc.Tick(now);
            long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            await using (var cmd = conn.CreateCommand())
            {
                cmd.Transaction = tx;
                cmd.CommandText = """
                    UPDATE tags SET deleted = 1, hlc = $hlc, local_seq = $seq WHERE id = $id;
                    """;
                cmd.Parameters.AddWithValue("$hlc", hlc);
                cmd.Parameters.AddWithValue("$seq", seq);
                cmd.Parameters.AddWithValue("$id", tagId);
                await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }

            var linkedTasks = new List<string>();
            await using (var sel = conn.CreateCommand())
            {
                sel.Transaction = tx;
                sel.CommandText = "SELECT task_id FROM task_tags WHERE tag_id = $tagId AND deleted = 0;";
                sel.Parameters.AddWithValue("$tagId", tagId);
                await using var reader = await sel.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    linkedTasks.Add(reader.GetString(0));
                }
            }

            foreach (string taskId in linkedTasks)
            {
                string linkHlc = _hlc.Tick(now);
                long linkSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await using var upd = conn.CreateCommand();
                upd.Transaction = tx;
                upd.CommandText = """
                    UPDATE task_tags SET deleted = 1, hlc = $hlc, local_seq = $seq
                    WHERE task_id = $taskId AND tag_id = $tagId;
                    """;
                upd.Parameters.AddWithValue("$hlc", linkHlc);
                upd.Parameters.AddWithValue("$seq", linkSeq);
                upd.Parameters.AddWithValue("$taskId", taskId);
                upd.Parameters.AddWithValue("$tagId", tagId);
                await upd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged();
    }

    public async Task SetTaskTagsAsync(
        string taskId,
        IReadOnlyList<string> tagIds,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(taskId);
        ArgumentNullException.ThrowIfNull(tagIds);
        long now = NowMs(nowMs);

        await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            await ReconcileTaskTagsInTxAsync(conn, tx, taskId, tagIds, now, cancellationToken).ConfigureAwait(false);
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged();
    }

    public async Task<IReadOnlyList<TagItem>> GetTagsForTaskAsync(
        string taskId,
        CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            Dictionary<string, List<TagItem>> map = await LoadTagsByTaskIdsAsync(conn, [taskId], cancellationToken).ConfigureAwait(false);
            return map.TryGetValue(taskId, out List<TagItem>? tags)
                ? (IReadOnlyList<TagItem>)tags
                : [];
        }, cancellationToken).ConfigureAwait(false);
    }

    // =========================================================================
    // Window Expansion & Timer
    // =========================================================================

    public async Task<int> ExpandRecurringWindowAsync(
        long? nowMs = null,
        int pastDays = 2,
        int futureDays = 60,
        CancellationToken cancellationToken = default)
    {
        long now = NowMs(nowMs);
        long windowStartMs = now - Math.Max(0, pastDays) * DayMs;
        long windowEndMs = now + Math.Max(1, futureDays) * DayMs;

        int insertedCount = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            var tasks = new List<TaskItem>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.Transaction = tx;
                cmd.CommandText = """
                    SELECT * FROM tasks
                    WHERE deleted = 0 AND archived = 0 AND trigger_type != 'timer';
                    """;
                await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    tasks.Add(ReadTask(reader));
                }
            }

            int totalInserted = 0;
            foreach (TaskItem task in tasks)
            {
                if (task.TriggerType == TriggerType.Inbox)
                {
                    if (await InsertOccurrenceIfMissingInTxAsync(conn, tx, task, null, now, cancellationToken).ConfigureAwait(false))
                    {
                        totalInserted++;
                    }
                    continue;
                }

                if (task.TriggerType == TriggerType.Interval)
                {
                    // Never generate multiple occurrences for interval tasks; only seed if completely missing any occurrence.
                    bool hasAny = await TaskHasAnyOccurrenceInTxAsync(conn, tx, task.Id, cancellationToken).ConfigureAwait(false);
                    if (!hasAny)
                    {
                        long initialMs = task.DueAtMs
                            ?? RecurrenceEngine.ComputeNextIntervalMs(task, task.CreatedAtMs > 0 ? task.CreatedAtMs : now);
                        if (await InsertOccurrenceIfMissingInTxAsync(conn, tx, task, initialMs, now, cancellationToken).ConfigureAwait(false))
                        {
                            totalInserted++;
                        }
                    }
                    continue;
                }

                long effectiveStart = EffectiveExpandStart(task, windowStartMs);
                IReadOnlyList<long> timestamps = RecurrenceEngine.Expand(task, effectiveStart, windowEndMs, _holidays);
                foreach (long scheduledAtMs in timestamps)
                {
                    if (await InsertOccurrenceIfMissingInTxAsync(conn, tx, task, scheduledAtMs, now, cancellationToken).ConfigureAwait(false))
                    {
                        totalInserted++;
                    }
                }
            }

            return totalInserted;
        }, cancellationToken).ConfigureAwait(false);

        if (insertedCount > 0)
        {
            RaiseDataChanged();
        }

        return insertedCount;
    }

    private static readonly Regex LegacyQuickTimerTitleRegex = new(
        @"^(\d+分钟快速倒计时|快速倒计时.*)$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    public async Task<Occurrence> StartTimerAsync(
        string taskId,
        long? nowMs = null,
        CancellationToken cancellationToken = default) =>
        await StartTimerAsync(taskId, nowMs, overrideMinutes: null, cancellationToken).ConfigureAwait(false);

    public async Task<Occurrence> StartTimerAsync(
        string taskId,
        long? nowMs,
        int? overrideMinutes,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(taskId);
        long now = NowMs(nowMs);

        Occurrence created = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            TaskItem task = await GetTaskByIdInTxAsync(conn, tx, taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false)
                ?? throw new KeyNotFoundException($"Timer task '{taskId}' not found.");

            if (task.TriggerType != TriggerType.Timer)
            {
                throw new InvalidOperationException($"Task '{taskId}' is not a timer template.");
            }

            // S-22: Archived timer templates cannot be started directly.
            if (task.Archived)
            {
                throw new InvalidOperationException("已归档的计时模板不能直接开始计时，请先取消归档。");
            }

            // S-33: Explicit duration override uses requested minutes for this run without mutating the template.
            int minutes = Math.Max(1, overrideMinutes is > 0 ? overrideMinutes.Value : (task.TimerMinutes ?? 1));
            long scheduledAtMs = RecurrenceEngine.ComputeTimerDueMs(now, minutes);

            // Guard against rapid double-click within the same second producing an identical deterministic ID.
            string occId = RecurrenceEngine.MakeOccurrenceId(task.Id, TriggerType.Timer, scheduledAtMs);
            while (await OccurrenceExistsInTxAsync(conn, tx, occId, cancellationToken).ConfigureAwait(false))
            {
                scheduledAtMs += 1000L;
                occId = RecurrenceEngine.MakeOccurrenceId(task.Id, TriggerType.Timer, scheduledAtMs);
            }

            var occ = new Occurrence
            {
                Id = occId,
                TaskId = task.Id,
                ScheduledAtMs = scheduledAtMs,
                State = OccurrenceState.Pending,
                SnoozeUntilMs = null,
                NagCount = 0,
                FiredLeadIndicesJson = "[]",
                NextFireAtMs = scheduledAtMs,
                LastFiredAtMs = null,
                CompletedAtMs = null,
                UpdatedAtMs = now,
                Hlc = _hlc.Tick(now),
                Deleted = false,
                LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false)
            };

            await InsertOccurrenceRowAsync(conn, tx, occ, cancellationToken).ConfigureAwait(false);

            string payload = JsonSerializer.Serialize(
                new ActionLogPayload(TimerMinutes: minutes),
                DomainJsonContext.Default.ActionLogPayload);

            await InsertActionLogInTxAsync(
                conn, tx, occ.Id, task.Id, ActionLogType.StartTimer, now, payload, cancellationToken).ConfigureAwait(false);

            return occ;
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged();
        return created;
    }

    /// <summary>
    /// F-23 / N-28: Starts a one-off ad-hoc timer recorded in the local-only <c>adhoc_timer_tasks</c> table.
    /// Excluded from templates &amp; All Tasks, and automatically soft-deleted upon completion/skip/miss (matching Android).
    /// </summary>
    public async Task<(TaskItem Task, Occurrence Occurrence)> StartAdhocTimerAsync(
        int minutes,
        string? title = null,
        AckMode ackMode = AckMode.Confirm,
        NagPolicy? nagPolicy = null,
        string? timezone = null,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        if (minutes < 1 || minutes > 1440)
        {
            throw new ArgumentOutOfRangeException(nameof(minutes), "倒计时分钟数应在 1 到 1440 之间。");
        }

        long now = NowMs(nowMs);
        string resolvedTitle = string.IsNullOrWhiteSpace(title)
            ? $"{minutes}分钟计时"
            : title.Trim();
        string resolvedTz = string.IsNullOrWhiteSpace(timezone)
            ? TimeZoneHelper.GetDefaultIanaTimeZoneId()
            : timezone.Trim();

        (TaskItem Task, Occurrence Occurrence) result = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            string taskId = _uuid.NextString();
            var task = new TaskItem
            {
                Id = taskId,
                Title = resolvedTitle,
                Notes = string.Empty,
                TriggerType = TriggerType.Timer,
                TimerMinutes = minutes,
                Timezone = resolvedTz,
                AckMode = ackMode,
                NagPolicyJson = (nagPolicy ?? NagPolicy.Default).ToJson(),
                CalendarMode = CalendarMode.Off,
                SubtasksJson = "[]",
                Archived = false,
                CreatedAtMs = now,
                UpdatedAtMs = now,
                Hlc = _hlc.Tick(now),
                Deleted = false,
                LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false)
            };

            await UpsertTaskVerbatimInTxAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);

            await using (var adhocCmd = conn.CreateCommand())
            {
                adhocCmd.Transaction = tx;
                adhocCmd.CommandText = """
                    INSERT OR REPLACE INTO adhoc_timer_tasks (task_id, created_at_ms)
                    VALUES ($task_id, $created_at_ms);
                    """;
                adhocCmd.Parameters.AddWithValue("$task_id", task.Id);
                adhocCmd.Parameters.AddWithValue("$created_at_ms", now);
                await adhocCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }

            long scheduledAtMs = RecurrenceEngine.ComputeTimerDueMs(now, minutes);
            string occId = RecurrenceEngine.MakeOccurrenceId(task.Id, TriggerType.Timer, scheduledAtMs);

            var occ = new Occurrence
            {
                Id = occId,
                TaskId = task.Id,
                ScheduledAtMs = scheduledAtMs,
                State = OccurrenceState.Pending,
                SnoozeUntilMs = null,
                NagCount = 0,
                FiredLeadIndicesJson = "[]",
                NextFireAtMs = scheduledAtMs,
                LastFiredAtMs = null,
                CompletedAtMs = null,
                UpdatedAtMs = now,
                Hlc = _hlc.Tick(now),
                Deleted = false,
                LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false)
            };

            await InsertOccurrenceRowAsync(conn, tx, occ, cancellationToken).ConfigureAwait(false);

            string payload = JsonSerializer.Serialize(
                new ActionLogPayload(TimerMinutes: minutes),
                DomainJsonContext.Default.ActionLogPayload);
            await InsertActionLogInTxAsync(
                conn, tx, occ.Id, task.Id, ActionLogType.StartTimer, now, payload, cancellationToken).ConfigureAwait(false);

            return (task, occ);
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged();
        return result;
    }

    /// <summary>
    /// F-23 / R11: Finds legacy permanent "N分钟快速倒计时" templates that have no running timer occurrence.
    /// </summary>
    public async Task<IReadOnlyList<TaskItem>> GetLegacyQuickTimerTemplatesAsync(
        CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            var matches = new List<TaskItem>();
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT t.*
                FROM tasks t
                WHERE t.deleted = 0
                  AND t.trigger_type = 'timer'
                  AND NOT EXISTS (SELECT 1 FROM adhoc_timer_tasks a WHERE a.task_id = t.id)
                  AND NOT EXISTS (
                      SELECT 1 FROM occurrences o
                      WHERE o.task_id = t.id
                        AND o.deleted = 0
                        AND o.state IN ('pending', 'fired', 'snoozed')
                  )
                ORDER BY t.created_at_ms DESC;
                """;
            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
            {
                TaskItem item = ReadTask(reader);
                if (LegacyQuickTimerTitleRegex.IsMatch(item.Title.Trim()))
                {
                    matches.Add(item);
                }
            }

            return (IReadOnlyList<TaskItem>)matches;
        }, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>
    /// F-23 / R11: Soft-deletes user-confirmed legacy quick-timer templates with fresh HLCs.
    /// </summary>
    public async Task<int> CleanupLegacyQuickTimerTemplatesAsync(
        IReadOnlyList<string> taskIds,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(taskIds);
        if (taskIds.Count == 0)
        {
            return 0;
        }

        long now = NowMs(nowMs);
        int deletedCount = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            int count = 0;
            foreach (string id in taskIds.Distinct(StringComparer.Ordinal))
            {
                if (string.IsNullOrWhiteSpace(id))
                {
                    continue;
                }

                TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, id, includeDeleted: false, cancellationToken).ConfigureAwait(false);
                if (task is null || task.TriggerType != TriggerType.Timer)
                {
                    continue;
                }

                task.Deleted = true;
                task.UpdatedAtMs = now;
                task.Hlc = _hlc.Tick(now);
                task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await UpsertTaskVerbatimInTxAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);
                count++;
            }

            return count;
        }, cancellationToken).ConfigureAwait(false);

        if (deletedCount > 0)
        {
            RaiseDataChanged();
        }

        return deletedCount;
    }

    private async Task<bool> IsAdhocTimerTaskInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string taskId,
        CancellationToken cancellationToken)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = "SELECT 1 FROM adhoc_timer_tasks WHERE task_id = $task_id LIMIT 1;";
        cmd.Parameters.AddWithValue("$task_id", taskId);
        return await cmd.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false) is not null;
    }

    private async Task MaybeSoftDeleteAdhocTaskInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        TaskItem task,
        long now,
        CancellationToken cancellationToken)
    {
        if (task.Deleted || !await IsAdhocTimerTaskInTxAsync(conn, tx, task.Id, cancellationToken).ConfigureAwait(false))
        {
            return;
        }

        task.Deleted = true;
        task.UpdatedAtMs = now;
        task.Hlc = _hlc.Tick(now);
        task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
        await UpsertTaskVerbatimInTxAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);
    }

    // =========================================================================
    // Occurrence State Machine Actions
    // =========================================================================

    public async Task<OccurrenceActionResult> MarkDoneAsync(
        string occurrenceId,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(occurrenceId);
        long now = NowMs(nowMs);

        bool changed = false;
        OccurrenceActionResult result = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            (Occurrence occ, TaskItem task) = await GetOccurrenceAndTaskRequiredInTxAsync(conn, tx, occurrenceId, cancellationToken).ConfigureAwait(false);

            OccurrenceTransitionResult transition = ReminderStateMachine.OnDone(occ, now);
            if (transition.LogAction is null)
            {
                // N-18 idempotent no-op: do not stamp HLC, log, or duplicate next interval.
                return new OccurrenceActionResult(occ, null);
            }

            changed = true;
            Occurrence updated = transition.Updated;
            updated.Hlc = _hlc.Tick(now);
            updated.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            await UpdateOccurrenceRowAsync(conn, tx, updated, cancellationToken).ConfigureAwait(false);
            await InsertActionLogInTxAsync(conn, tx, updated.Id, task.Id, transition.LogAction.Value, now, null, cancellationToken).ConfigureAwait(false);

            Occurrence? nextIntervalOcc = null;
            if (task.TriggerType == TriggerType.Interval && !task.Deleted && !task.Archived)
            {
                nextIntervalOcc = await ScheduleNextIntervalOccurrenceInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);
            }

            // F-23 / N-28: Auto soft-delete ad-hoc timer task upon completion.
            await MaybeSoftDeleteAdhocTaskInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);

            return new OccurrenceActionResult(updated, nextIntervalOcc);
        }, cancellationToken).ConfigureAwait(false);

        if (changed)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: [occurrenceId]));
        }
        return result;
    }

    public async Task<OccurrenceActionResult> MarkSkippedAsync(
        string occurrenceId,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(occurrenceId);
        long now = NowMs(nowMs);

        bool changed = false;
        OccurrenceActionResult result = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            (Occurrence occ, TaskItem task) = await GetOccurrenceAndTaskRequiredInTxAsync(conn, tx, occurrenceId, cancellationToken).ConfigureAwait(false);

            OccurrenceTransitionResult transition = ReminderStateMachine.OnSkip(occ, now);
            if (transition.LogAction is null)
            {
                return new OccurrenceActionResult(occ, null);
            }

            changed = true;
            Occurrence updated = transition.Updated;
            updated.Hlc = _hlc.Tick(now);
            updated.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            await UpdateOccurrenceRowAsync(conn, tx, updated, cancellationToken).ConfigureAwait(false);
            await InsertActionLogInTxAsync(conn, tx, updated.Id, task.Id, transition.LogAction.Value, now, null, cancellationToken).ConfigureAwait(false);

            Occurrence? nextIntervalOcc = null;
            if (task.TriggerType == TriggerType.Interval && !task.Deleted && !task.Archived)
            {
                nextIntervalOcc = await ScheduleNextIntervalOccurrenceInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);
            }

            // F-23 / N-28: Auto soft-delete ad-hoc timer task when skipped/cancelled.
            await MaybeSoftDeleteAdhocTaskInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);

            return new OccurrenceActionResult(updated, nextIntervalOcc);
        }, cancellationToken).ConfigureAwait(false);

        if (changed)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: [occurrenceId]));
        }
        return result;
    }

    public async Task<Occurrence> SnoozeOccurrenceAsync(
        string occurrenceId,
        long snoozeUntilMs,
        long? nowMs = null,
        int? snoozeMinutes = null,
        CancellationToken cancellationToken = default)
    {
        return await SnoozeOccurrenceInternalAsync(
            occurrenceId,
            nowMs,
            snoozeMinutes,
            _ => snoozeUntilMs,
            cancellationToken).ConfigureAwait(false);
    }

    /// <summary>
    /// Extends an active or overdue occurrence by <paramref name="minutes"/> from max(now, currentDue),
    /// ensuring "+10 分钟" on a running countdown timer extends it instead of shortening it.
    /// </summary>
    public async Task<Occurrence> ExtendOccurrenceMinutesAsync(
        string occurrenceId,
        int minutes,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        int clampedMinutes = Math.Max(1, minutes);
        long addMs = clampedMinutes * 60_000L;
        long now = NowMs(nowMs);

        return await SnoozeOccurrenceInternalAsync(
            occurrenceId,
            now,
            clampedMinutes,
            occ =>
            {
                long currentDueMs = occ.SnoozeUntilMs ?? occ.ScheduledAtMs ?? now;
                return Math.Max(now, currentDueMs) + addMs;
            },
            cancellationToken).ConfigureAwait(false);
    }

    private async Task<Occurrence> SnoozeOccurrenceInternalAsync(
        string occurrenceId,
        long? nowMs,
        int? snoozeMinutes,
        Func<Occurrence, long> computeTargetMs,
        CancellationToken cancellationToken)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(occurrenceId);
        long now = NowMs(nowMs);

        bool changed = false;
        Occurrence updated = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            (Occurrence occ, TaskItem task) = await GetOccurrenceAndTaskRequiredInTxAsync(conn, tx, occurrenceId, cancellationToken).ConfigureAwait(false);

            long snoozeUntilMs = computeTargetMs(occ);
            OccurrenceTransitionResult transition = ReminderStateMachine.OnSnooze(occ, task, snoozeUntilMs, now);
            if (transition.LogAction is null)
            {
                // N-17 / R-02 terminal guard: do not mutate DB or logs.
                return occ;
            }

            changed = true;
            Occurrence next = transition.Updated;
            next.Hlc = _hlc.Tick(now);
            next.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            await UpdateOccurrenceRowAsync(conn, tx, next, cancellationToken).ConfigureAwait(false);

            string payload = JsonSerializer.Serialize(
                new ActionLogPayload(SnoozeMinutes: snoozeMinutes, SnoozeUntilMs: snoozeUntilMs),
                DomainJsonContext.Default.ActionLogPayload);
            await InsertActionLogInTxAsync(conn, tx, next.Id, task.Id, transition.LogAction.Value, now, payload, cancellationToken).ConfigureAwait(false);

            return next;
        }, cancellationToken).ConfigureAwait(false);

        if (changed)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: [occurrenceId]));
        }
        return updated;
    }

    public async Task<Occurrence> ReopenOccurrenceAsync(
        string occurrenceId,
        long? nowMs = null,
        CancellationToken cancellationToken = default,
        bool isUndo = true)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(occurrenceId);
        long now = NowMs(nowMs);

        Occurrence updated = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            (Occurrence occ, TaskItem task) = await GetOccurrenceAndTaskRequiredInTxAsync(conn, tx, occurrenceId, cancellationToken).ConfigureAwait(false);
            OccurrenceState prevState = occ.State;

            OccurrenceTransitionResult transition = ReminderStateMachine.OnReopen(occ, task, now);
            Occurrence next = transition.Updated;
            next.Hlc = _hlc.Tick(now);
            next.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            await UpdateOccurrenceRowAsync(conn, tx, next, cancellationToken).ConfigureAwait(false);
            if (transition.LogAction.HasValue)
            {
                // N-61 / spec/data-model.md §4: Include {"undo":true,"from":"<prev_state>"} payload on undo/reopen.
                string payload = JsonSerializer.Serialize(
                    new ActionLogPayload(Undo: isUndo ? true : null, From: prevState.ToWireString()),
                    DomainJsonContext.Default.ActionLogPayload);
                await InsertActionLogInTxAsync(conn, tx, next.Id, task.Id, transition.LogAction.Value, now, payload, cancellationToken).ConfigureAwait(false);
            }

            // F-23: Revive auto-deleted ad-hoc timer task if reopened (e.g., via Undo).
            if (task.Deleted && await IsAdhocTimerTaskInTxAsync(conn, tx, task.Id, cancellationToken).ConfigureAwait(false))
            {
                task.Deleted = false;
                task.UpdatedAtMs = now;
                task.Hlc = _hlc.Tick(now);
                task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await UpsertTaskVerbatimInTxAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);
            }

            return next;
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged();
        return updated;
    }

    /// <summary>
    /// I-09a: Restores an occurrence's pre-snooze state, SnoozeUntilMs, and NextFireAtMs for undo.
    /// </summary>
    public async Task<Occurrence?> RestoreSnoozeStateAsync(
        string occurrenceId,
        OccurrenceState prevState,
        long? prevSnoozeUntilMs,
        long? prevNextFireAtMs,
        int prevNagCount,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(occurrenceId);
        long now = NowMs(nowMs);

        Occurrence? updated = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            (Occurrence occ, TaskItem task) = await GetOccurrenceAndTaskRequiredInTxAsync(conn, tx, occurrenceId, cancellationToken).ConfigureAwait(false);
            OccurrenceState fromState = occ.State;

            Occurrence next = occ.Clone();
            next.State = prevState;
            next.SnoozeUntilMs = prevSnoozeUntilMs;
            next.NagCount = prevNagCount;
            next.NextFireAtMs = prevNextFireAtMs ?? (prevState == OccurrenceState.Pending && occ.ScheduledAtMs.HasValue
                ? ReminderStateMachine.ComputeInitialNextFireAt(task, occ.ScheduledAtMs.Value, now, occ.GetFiredLeadIndices())
                : null);
            next.UpdatedAtMs = now;
            next.Hlc = _hlc.Tick(now);
            next.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            await UpdateOccurrenceRowAsync(conn, tx, next, cancellationToken).ConfigureAwait(false);
            string payload = JsonSerializer.Serialize(
                new ActionLogPayload(Undo: true, From: fromState.ToWireString()),
                DomainJsonContext.Default.ActionLogPayload);
            await InsertActionLogInTxAsync(conn, tx, next.Id, task.Id, ActionLogType.Reopen, now, payload, cancellationToken).ConfigureAwait(false);
            return next;
        }, cancellationToken).ConfigureAwait(false);

        if (updated is not null)
        {
            RaiseDataChanged();
        }

        return updated;
    }

    /// <summary>
    /// I-07 / F-03: Schedules an Inbox task to a specific Once timestamp (reversible via RevertTaskToInboxAsync).
    /// </summary>
    public async Task<TaskItem?> ScheduleInboxTaskAsync(
        string taskId,
        long dueAtMs,
        AckMode? ackMode = null,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        TaskItem? existing = await GetTaskByIdAsync(taskId, includeDeleted: false, cancellationToken: cancellationToken).ConfigureAwait(false);
        if (existing is null)
        {
            return null;
        }

        existing.TriggerType = TriggerType.Once;
        existing.DueAtMs = dueAtMs;
        if (ackMode.HasValue)
        {
            existing.AckMode = ackMode.Value;
        }

        return await UpdateTaskAsync(existing, tagIds: null, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);
    }

    /// <summary>
    /// I-09a: Reverts a scheduled task back into Inbox (undo for ScheduleInboxTaskAsync).
    /// </summary>
    public async Task<TaskItem?> RevertTaskToInboxAsync(
        string taskId,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        TaskItem? existing = await GetTaskByIdAsync(taskId, includeDeleted: false, cancellationToken: cancellationToken).ConfigureAwait(false);
        if (existing is null)
        {
            return null;
        }

        existing.TriggerType = TriggerType.Inbox;
        existing.DueAtMs = null;
        existing.CalendarMode = CalendarMode.Off;
        return await UpdateTaskAsync(existing, tagIds: null, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);
    }

    /// <summary>
    /// F-12 / F-13: Marks multiple occurrences done cleanly, returning the list of actually completed IDs for batch undo.
    /// </summary>
    public async Task<IReadOnlyList<string>> MarkMultipleDoneAsync(
        IEnumerable<string> occurrenceIds,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        var completed = new List<string>();
        foreach (string id in occurrenceIds.Distinct(StringComparer.Ordinal))
        {
            OccurrenceActionResult res = await MarkDoneAsync(id, nowMs, cancellationToken).ConfigureAwait(false);
            if (res.UpdatedOccurrence.State == OccurrenceState.Done)
            {
                completed.Add(id);
            }
        }

        return completed;
    }

    /// <summary>
    /// F-12 / F-13: Snoozes multiple occurrences to target timestamp, returning pre-snooze snapshots for batch undo.
    /// </summary>
    public async Task<IReadOnlyList<(string OccurrenceId, OccurrenceState PrevState, long? PrevSnoozeUntilMs, long? PrevNextFireAtMs, int PrevNagCount)>> SnoozeMultipleAsync(
        IEnumerable<string> occurrenceIds,
        long snoozeUntilMs,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        var snapshots = new List<(string, OccurrenceState, long?, long?, int)>();
        foreach (string id in occurrenceIds.Distinct(StringComparer.Ordinal))
        {
            OccurrenceWithTask? before = await GetOccurrenceWithTaskAsync(id, cancellationToken).ConfigureAwait(false);
            if (before is null || before.Occurrence.State is OccurrenceState.Done or OccurrenceState.Skipped)
            {
                continue;
            }

            await SnoozeOccurrenceAsync(id, snoozeUntilMs, nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);
            snapshots.Add((id, before.Occurrence.State, before.Occurrence.SnoozeUntilMs, before.Occurrence.NextFireAtMs, before.Occurrence.NagCount));
        }

        return snapshots;
    }

    public Task<FireTransitionResult?> ProcessFireAsync(
        string occurrenceId,
        long? firedAtMs = null,
        CancellationToken cancellationToken = default) =>
        ProcessFireAsync(occurrenceId, firedAtMs, quietHours: null, localTimezone: null, cancellationToken);

    public async Task<FireTransitionResult?> ProcessFireAsync(
        string occurrenceId,
        long? firedAtMs,
        QuietHoursPolicy? quietHours,
        string? localTimezone = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(occurrenceId);
        long now = NowMs(firedAtMs);
        string tz = string.IsNullOrWhiteSpace(localTimezone)
            ? TimeZoneHelper.GetDefaultIanaTimeZoneId()
            : localTimezone;

        bool persisted = false;
        FireTransitionResult? result = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            Occurrence? occ = await GetOccurrenceByIdInTxAsync(conn, tx, occurrenceId, cancellationToken).ConfigureAwait(false);
            if (occ is null || occ.Deleted)
            {
                return null;
            }

            TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, occ.TaskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
            if (task is null || task.Archived)
            {
                return null;
            }

            FireTransitionResult transition = ReminderStateMachine.OnFire(occ, task, now);
            if (transition.LogAction is null)
            {
                // S-06: Spurious early deadline wake may recalculate NextFireAtMs without writing an ActionLog.
                if (transition.Updated.NextFireAtMs != occ.NextFireAtMs)
                {
                    Occurrence fixedOcc = transition.Updated;
                    fixedOcc.Hlc = _hlc.Tick(now);
                    fixedOcc.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                    await UpdateOccurrenceRowAsync(conn, tx, fixedOcc, cancellationToken).ConfigureAwait(false);
                    persisted = true;
                }

                return transition;
            }

            Occurrence next = transition.Updated;

            // S-02 (spec/recurrence.md v1.1 D5): When suppressed by Quiet Hours, still execute onFire,
            // defer any subsequent nag NextFireAtMs to Quiet Hours end, and return SuppressedByQuietHours=true
            // so caller delivers a silent non-popup notification.
            bool suppressed = quietHours is not null &&
                transition.ShouldNotify &&
                QuietHoursEngine.ShouldSuppressNotification(
                    now,
                    tz,
                    task.AckMode,
                    transition.IsLeadReminder,
                    quietHours);

            if (suppressed && next.NextFireAtMs.HasValue)
            {
                next.NextFireAtMs = QuietHoursEngine.ComputeDeferredNextFireMs(
                    now,
                    next.NextFireAtMs,
                    tz,
                    task.AckMode,
                    transition.IsLeadReminder,
                    quietHours!);
            }

            next.Hlc = _hlc.Tick(now);
            next.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            await UpdateOccurrenceRowAsync(conn, tx, next, cancellationToken).ConfigureAwait(false);

            string payload = JsonSerializer.Serialize(
                new ActionLogPayload(
                    NagCount: transition.IsLeadReminder ? null : next.NagCount,
                    LeadMinutes: transition.LeadMinutesFired),
                DomainJsonContext.Default.ActionLogPayload);

            await InsertActionLogInTxAsync(conn, tx, next.Id, task.Id, transition.LogAction.Value, now, payload, cancellationToken).ConfigureAwait(false);

            // F-23 / D3+D6: If an ad-hoc timer auto-completed or transitioned to terminal state, soft-delete its task.
            if (next.State is OccurrenceState.Done or OccurrenceState.Skipped or OccurrenceState.Missed)
            {
                await MaybeSoftDeleteAdhocTaskInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);
            }

            persisted = true;
            return transition with { Updated = next, SuppressedByQuietHours = suppressed };
        }, cancellationToken).ConfigureAwait(false);

        if (persisted)
        {
            RaiseDataChanged();
        }

        return result;
    }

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

    // =========================================================================
    // M2 Sync: Digest, Export, and Atomic Deterministic LWW Merge
    // =========================================================================

    public async Task<(long CurrentLocalSeq, string Digest)> ComputeDigestAsync(
        CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            await using var tx = (SqliteTransaction)await conn.BeginTransactionAsync(cancellationToken).ConfigureAwait(false);
            long seq = await AppDatabase.GetCurrentLocalSeqInTxAsync(conn, tx, cancellationToken).ConfigureAwait(false);
            string digest = await ComputeDigestOnlyInTxAsync(conn, tx, cancellationToken).ConfigureAwait(false);
            return (seq, digest);
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<(long CurrentLocalSeq, string Digest, SyncChangeset Changes)> ExportChangesSinceAsync(
        long sinceSeq,
        bool full,
        string? clientDigest = null,
        CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            await using var tx = (SqliteTransaction)await conn.BeginTransactionAsync(cancellationToken).ConfigureAwait(false);
            long currentSeq = await AppDatabase.GetCurrentLocalSeqInTxAsync(conn, tx, cancellationToken).ConfigureAwait(false);
            string digest = await ComputeDigestOnlyInTxAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            // Fast path for pre-fire quick check & already-converged peers (spec/protocol.md §5.3).
            if (!full &&
                sinceSeq == currentSeq &&
                !string.IsNullOrEmpty(clientDigest) &&
                string.Equals(clientDigest, digest, StringComparison.OrdinalIgnoreCase))
            {
                return (currentSeq, digest, new SyncChangeset());
            }

            string filterClause = full ? string.Empty : "WHERE local_seq > $sinceSeq";

            var tasks = new List<SyncTaskDto>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.Transaction = tx;
                cmd.CommandText = $"""
                    SELECT id, title, notes, trigger_type, rrule, interval_days, timer_minutes,
                           due_at_ms, time_of_day_minutes, timezone, lead_reminders_json,
                           lunar_month, lunar_day, lunar_is_leap, ack_mode, nag_policy_json,
                           calendar_mode, subtasks_json, archived, created_at_ms, updated_at_ms,
                           hlc, deleted
                    FROM tasks
                    {filterClause}
                    ORDER BY local_seq ASC, id ASC;
                    """;
                if (!full) cmd.Parameters.AddWithValue("$sinceSeq", sinceSeq);
                await using var r = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await r.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    tasks.Add(new SyncTaskDto
                    {
                        Id = r.GetString(0),
                        Title = r.GetString(1),
                        Notes = r.GetString(2),
                        TriggerType = r.GetString(3),
                        RRule = r.IsDBNull(4) ? null : r.GetString(4),
                        IntervalDays = r.IsDBNull(5) ? null : r.GetInt32(5),
                        TimerMinutes = r.IsDBNull(6) ? null : r.GetInt32(6),
                        DueAtMs = r.IsDBNull(7) ? null : r.GetInt64(7),
                        TimeOfDayMinutes = r.IsDBNull(8) ? null : r.GetInt32(8),
                        Timezone = r.GetString(9),
                        LeadRemindersJson = r.GetString(10),
                        LunarMonth = r.IsDBNull(11) ? null : r.GetInt32(11),
                        LunarDay = r.IsDBNull(12) ? null : r.GetInt32(12),
                        LunarIsLeap = r.GetInt64(13) != 0,
                        AckMode = r.GetString(14),
                        NagPolicyJson = r.GetString(15),
                        CalendarMode = r.GetString(16),
                        SubtasksJson = r.GetString(17),
                        Archived = r.GetInt64(18) != 0,
                        CreatedAtMs = r.GetInt64(19),
                        UpdatedAtMs = r.GetInt64(20),
                        Hlc = r.GetString(21),
                        Deleted = r.GetInt64(22) != 0
                    });
                }
            }

            var tags = new List<SyncTagDto>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.Transaction = tx;
                cmd.CommandText = $"""
                    SELECT id, name, color_hex, hlc, deleted
                    FROM tags
                    {filterClause}
                    ORDER BY local_seq ASC, id ASC;
                    """;
                if (!full) cmd.Parameters.AddWithValue("$sinceSeq", sinceSeq);
                await using var r = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await r.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    tags.Add(new SyncTagDto
                    {
                        Id = r.GetString(0),
                        Name = r.GetString(1),
                        ColorHex = r.GetString(2),
                        Hlc = r.GetString(3),
                        Deleted = r.GetInt64(4) != 0
                    });
                }
            }

            var occurrences = new List<SyncOccurrenceDto>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.Transaction = tx;
                cmd.CommandText = $"""
                    SELECT id, task_id, scheduled_at_ms, state, snooze_until_ms, nag_count,
                           fired_lead_indices_json, next_fire_at_ms, last_fired_at_ms,
                           completed_at_ms, updated_at_ms, hlc, deleted
                    FROM occurrences
                    {filterClause}
                    ORDER BY local_seq ASC, id ASC;
                    """;
                if (!full) cmd.Parameters.AddWithValue("$sinceSeq", sinceSeq);
                await using var r = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await r.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    occurrences.Add(new SyncOccurrenceDto
                    {
                        Id = r.GetString(0),
                        TaskId = r.GetString(1),
                        ScheduledAtMs = r.IsDBNull(2) ? null : r.GetInt64(2),
                        State = r.GetString(3),
                        SnoozeUntilMs = r.IsDBNull(4) ? null : r.GetInt64(4),
                        NagCount = r.GetInt32(5),
                        FiredLeadIndicesJson = r.GetString(6),
                        NextFireAtMs = r.IsDBNull(7) ? null : r.GetInt64(7),
                        LastFiredAtMs = r.IsDBNull(8) ? null : r.GetInt64(8),
                        CompletedAtMs = r.IsDBNull(9) ? null : r.GetInt64(9),
                        UpdatedAtMs = r.GetInt64(10),
                        Hlc = r.GetString(11),
                        Deleted = r.GetInt64(12) != 0
                    });
                }
            }

            var taskTags = new List<SyncTaskTagDto>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.Transaction = tx;
                cmd.CommandText = $"""
                    SELECT task_id, tag_id, hlc, deleted
                    FROM task_tags
                    {filterClause}
                    ORDER BY local_seq ASC, task_id ASC, tag_id ASC;
                    """;
                if (!full) cmd.Parameters.AddWithValue("$sinceSeq", sinceSeq);
                await using var r = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await r.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    taskTags.Add(new SyncTaskTagDto
                    {
                        TaskId = r.GetString(0),
                        TagId = r.GetString(1),
                        Hlc = r.GetString(2),
                        Deleted = r.GetInt64(3) != 0
                    });
                }
            }

            var actionLogs = new List<SyncActionLogDto>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.Transaction = tx;
                cmd.CommandText = $"""
                    SELECT id, occurrence_id, task_id, action, device_id, at_ms, payload_json
                    FROM action_logs
                    {filterClause}
                    ORDER BY local_seq ASC, id ASC;
                    """;
                if (!full) cmd.Parameters.AddWithValue("$sinceSeq", sinceSeq);
                await using var r = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await r.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    actionLogs.Add(new SyncActionLogDto
                    {
                        Id = r.GetString(0),
                        OccurrenceId = r.GetString(1),
                        TaskId = r.GetString(2),
                        Action = r.GetString(3),
                        DeviceId = r.GetString(4),
                        AtMs = r.GetInt64(5),
                        PayloadJson = r.IsDBNull(6) ? null : r.GetString(6)
                    });
                }
            }

            var changeset = new SyncChangeset
            {
                Tasks = tasks,
                Occurrences = occurrences,
                Tags = tags,
                TaskTags = taskTags,
                ActionLogs = actionLogs
            };

            return (currentSeq, digest, changeset);
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<MergeRemoteResult> MergeRemoteChangesAsync(
        SyncChangeset changes,
        string? originDeviceId = null,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(changes);
        long now = NowMs(nowMs);
        var receivedHlcs = new List<string>();

        MergeRemoteResult result = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            await using (var deferCmd = conn.CreateCommand())
            {
                deferCmd.Transaction = tx;
                deferCmd.CommandText = "PRAGMA defer_foreign_keys = ON;";
                await deferCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }

            long preMergeSeq = await AppDatabase.GetCurrentLocalSeqInTxAsync(conn, tx, cancellationToken).ConfigureAwait(false);
            int appliedCount = 0;
            var cancelledOccurrenceIds = new HashSet<string>(StringComparer.Ordinal);
            var newlyDeactivatedTaskIds = new HashSet<string>(StringComparer.Ordinal);

            // 1. tasks (PK: id)
            foreach (SyncTaskDto remote in changes.Tasks)
            {
                ArgumentException.ThrowIfNullOrWhiteSpace(remote.Id);
                ArgumentException.ThrowIfNullOrWhiteSpace(remote.Hlc);
                receivedHlcs.Add(remote.Hlc);

                string? localHlc = null;
                await using (var sel = conn.CreateCommand())
                {
                    sel.Transaction = tx;
                    sel.CommandText = "SELECT hlc FROM tasks WHERE id = $id LIMIT 1;";
                    sel.Parameters.AddWithValue("$id", remote.Id);
                    object? scalar = await sel.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
                    localHlc = scalar is null || scalar is DBNull ? null : Convert.ToString(scalar);
                }

                if (!SyncMergeEngine.ShouldApplyLww(localHlc, remote.Hlc))
                {
                    continue;
                }

                // Validate wire enums before persisting.
                TriggerType triggerType = EnumWireExtensions.ParseTriggerType(remote.TriggerType);
                AckMode ackMode = EnumWireExtensions.ParseAckMode(remote.AckMode);
                CalendarMode calendarMode = EnumWireExtensions.ParseCalendarMode(remote.CalendarMode);

                long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                var task = new TaskItem
                {
                    Id = remote.Id,
                    Title = remote.Title ?? string.Empty,
                    Notes = remote.Notes ?? string.Empty,
                    TriggerType = triggerType,
                    RRule = remote.RRule,
                    IntervalDays = remote.IntervalDays,
                    TimerMinutes = remote.TimerMinutes,
                    DueAtMs = remote.DueAtMs,
                    TimeOfDayMinutes = remote.TimeOfDayMinutes,
                    Timezone = string.IsNullOrWhiteSpace(remote.Timezone) ? "UTC" : remote.Timezone,
                    LeadRemindersJson = string.IsNullOrWhiteSpace(remote.LeadRemindersJson) ? "[]" : remote.LeadRemindersJson,
                    LunarMonth = remote.LunarMonth,
                    LunarDay = remote.LunarDay,
                    LunarIsLeap = remote.LunarIsLeap,
                    AckMode = ackMode,
                    NagPolicyJson = string.IsNullOrWhiteSpace(remote.NagPolicyJson) ? NagPolicy.Default.ToJson() : remote.NagPolicyJson,
                    CalendarMode = calendarMode,
                    SubtasksJson = string.IsNullOrWhiteSpace(remote.SubtasksJson) ? "[]" : remote.SubtasksJson,
                    Archived = remote.Archived,
                    CreatedAtMs = remote.CreatedAtMs,
                    UpdatedAtMs = remote.UpdatedAtMs,
                    Hlc = remote.Hlc,
                    Deleted = remote.Deleted,
                    LocalSeq = seq
                };

                await UpsertTaskVerbatimInTxAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);
                appliedCount++;

                if (remote.Deleted || remote.Archived)
                {
                    newlyDeactivatedTaskIds.Add(remote.Id);
                }
            }

            // 2. tags (PK: id)
            foreach (SyncTagDto remote in changes.Tags)
            {
                ArgumentException.ThrowIfNullOrWhiteSpace(remote.Id);
                ArgumentException.ThrowIfNullOrWhiteSpace(remote.Hlc);
                receivedHlcs.Add(remote.Hlc);

                string? localHlc = null;
                await using (var sel = conn.CreateCommand())
                {
                    sel.Transaction = tx;
                    sel.CommandText = "SELECT hlc FROM tags WHERE id = $id LIMIT 1;";
                    sel.Parameters.AddWithValue("$id", remote.Id);
                    object? scalar = await sel.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
                    localHlc = scalar is null || scalar is DBNull ? null : Convert.ToString(scalar);
                }

                if (!SyncMergeEngine.ShouldApplyLww(localHlc, remote.Hlc))
                {
                    continue;
                }

                long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await using var upsert = conn.CreateCommand();
                upsert.Transaction = tx;
                upsert.CommandText = """
                    INSERT INTO tags (id, name, color_hex, hlc, deleted, local_seq)
                    VALUES ($id, $name, $color_hex, $hlc, $deleted, $local_seq)
                    ON CONFLICT(id) DO UPDATE SET
                        name = excluded.name,
                        color_hex = excluded.color_hex,
                        hlc = excluded.hlc,
                        deleted = excluded.deleted,
                        local_seq = excluded.local_seq;
                    """;
                upsert.Parameters.AddWithValue("$id", remote.Id);
                upsert.Parameters.AddWithValue("$name", remote.Name ?? string.Empty);
                upsert.Parameters.AddWithValue("$color_hex", string.IsNullOrWhiteSpace(remote.ColorHex) ? TagPalette.Colors[0] : remote.ColorHex);
                upsert.Parameters.AddWithValue("$hlc", remote.Hlc);
                upsert.Parameters.AddWithValue("$deleted", remote.Deleted ? 1 : 0);
                upsert.Parameters.AddWithValue("$local_seq", seq);
                await upsert.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
                appliedCount++;
            }

            // 3. occurrences (PK: id)
            foreach (SyncOccurrenceDto remote in changes.Occurrences)
            {
                ArgumentException.ThrowIfNullOrWhiteSpace(remote.Id);
                ArgumentException.ThrowIfNullOrWhiteSpace(remote.TaskId);
                ArgumentException.ThrowIfNullOrWhiteSpace(remote.Hlc);
                receivedHlcs.Add(remote.Hlc);

                string? localHlc = null;
                await using (var sel = conn.CreateCommand())
                {
                    sel.Transaction = tx;
                    sel.CommandText = "SELECT hlc FROM occurrences WHERE id = $id LIMIT 1;";
                    sel.Parameters.AddWithValue("$id", remote.Id);
                    object? scalar = await sel.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
                    localHlc = scalar is null || scalar is DBNull ? null : Convert.ToString(scalar);
                }

                if (!SyncMergeEngine.ShouldApplyLww(localHlc, remote.Hlc))
                {
                    continue;
                }

                OccurrenceState parsedState = EnumWireExtensions.ParseOccurrenceState(remote.State);
                long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                var occ = new Occurrence
                {
                    Id = remote.Id,
                    TaskId = remote.TaskId,
                    ScheduledAtMs = remote.ScheduledAtMs,
                    State = parsedState,
                    SnoozeUntilMs = remote.SnoozeUntilMs,
                    NagCount = remote.NagCount,
                    FiredLeadIndicesJson = string.IsNullOrWhiteSpace(remote.FiredLeadIndicesJson) ? "[]" : remote.FiredLeadIndicesJson,
                    NextFireAtMs = remote.NextFireAtMs,
                    LastFiredAtMs = remote.LastFiredAtMs,
                    CompletedAtMs = remote.CompletedAtMs,
                    UpdatedAtMs = remote.UpdatedAtMs,
                    Hlc = remote.Hlc,
                    Deleted = remote.Deleted,
                    LocalSeq = seq
                };

                await UpsertOccurrenceVerbatimInTxAsync(conn, tx, occ, cancellationToken).ConfigureAwait(false);
                appliedCount++;

                if (remote.Deleted ||
                    parsedState is OccurrenceState.Done or OccurrenceState.Skipped or OccurrenceState.Missed or OccurrenceState.Snoozed)
                {
                    cancelledOccurrenceIds.Add(remote.Id);
                }
            }

            // Cancel notifications/timers for any occurrence belonging to tasks newly marked deleted/archived.
            foreach (string taskId in newlyDeactivatedTaskIds)
            {
                await using var sel = conn.CreateCommand();
                sel.Transaction = tx;
                sel.CommandText = "SELECT id FROM occurrences WHERE task_id = $taskId;";
                sel.Parameters.AddWithValue("$taskId", taskId);
                await using var reader = await sel.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    cancelledOccurrenceIds.Add(reader.GetString(0));
                }
            }

            // 4. task_tags (PK: (task_id, tag_id))
            foreach (SyncTaskTagDto remote in changes.TaskTags)
            {
                ArgumentException.ThrowIfNullOrWhiteSpace(remote.TaskId);
                ArgumentException.ThrowIfNullOrWhiteSpace(remote.TagId);
                ArgumentException.ThrowIfNullOrWhiteSpace(remote.Hlc);
                receivedHlcs.Add(remote.Hlc);

                string? localHlc = null;
                await using (var sel = conn.CreateCommand())
                {
                    sel.Transaction = tx;
                    sel.CommandText = "SELECT hlc FROM task_tags WHERE task_id = $taskId AND tag_id = $tagId LIMIT 1;";
                    sel.Parameters.AddWithValue("$taskId", remote.TaskId);
                    sel.Parameters.AddWithValue("$tagId", remote.TagId);
                    object? scalar = await sel.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
                    localHlc = scalar is null || scalar is DBNull ? null : Convert.ToString(scalar);
                }

                if (!SyncMergeEngine.ShouldApplyLww(localHlc, remote.Hlc))
                {
                    continue;
                }

                long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await using var upsert = conn.CreateCommand();
                upsert.Transaction = tx;
                upsert.CommandText = """
                    INSERT INTO task_tags (task_id, tag_id, hlc, deleted, local_seq)
                    VALUES ($task_id, $tag_id, $hlc, $deleted, $local_seq)
                    ON CONFLICT(task_id, tag_id) DO UPDATE SET
                        hlc = excluded.hlc,
                        deleted = excluded.deleted,
                        local_seq = excluded.local_seq;
                    """;
                upsert.Parameters.AddWithValue("$task_id", remote.TaskId);
                upsert.Parameters.AddWithValue("$tag_id", remote.TagId);
                upsert.Parameters.AddWithValue("$hlc", remote.Hlc);
                upsert.Parameters.AddWithValue("$deleted", remote.Deleted ? 1 : 0);
                upsert.Parameters.AddWithValue("$local_seq", seq);
                await upsert.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
                appliedCount++;
            }

            // 5. action_logs (PK: id, append-only immutable)
            foreach (SyncActionLogDto remote in changes.ActionLogs)
            {
                ArgumentException.ThrowIfNullOrWhiteSpace(remote.Id);
                ActionLogType parsedAction = EnumWireExtensions.ParseActionLogType(remote.Action);

                bool exists;
                await using (var sel = conn.CreateCommand())
                {
                    sel.Transaction = tx;
                    sel.CommandText = "SELECT 1 FROM action_logs WHERE id = $id LIMIT 1;";
                    sel.Parameters.AddWithValue("$id", remote.Id);
                    exists = await sel.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false) is not null;
                }

                if (exists)
                {
                    continue;
                }

                long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await using var ins = conn.CreateCommand();
                ins.Transaction = tx;
                ins.CommandText = """
                    INSERT OR IGNORE INTO action_logs (
                        id, occurrence_id, task_id, action, device_id, at_ms, payload_json, local_seq
                    ) VALUES (
                        $id, $occurrence_id, $task_id, $action, $device_id, $at_ms, $payload_json, $local_seq
                    );
                    """;
                ins.Parameters.AddWithValue("$id", remote.Id);
                ins.Parameters.AddWithValue("$occurrence_id", remote.OccurrenceId ?? string.Empty);
                ins.Parameters.AddWithValue("$task_id", remote.TaskId ?? string.Empty);
                ins.Parameters.AddWithValue("$action", parsedAction.ToWireString());
                ins.Parameters.AddWithValue("$device_id", remote.DeviceId ?? string.Empty);
                ins.Parameters.AddWithValue("$at_ms", remote.AtMs);
                ins.Parameters.AddWithValue("$payload_json", (object?)remote.PayloadJson ?? DBNull.Value);
                ins.Parameters.AddWithValue("$local_seq", seq);
                int rows = await ins.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
                if (rows > 0)
                {
                    appliedCount++;
                }
            }

            long postMergeSeq = await AppDatabase.GetCurrentLocalSeqInTxAsync(conn, tx, cancellationToken).ConfigureAwait(false);
            string postMergeDigest = await ComputeDigestOnlyInTxAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            return new MergeRemoteResult(
                PreMergeSeq: preMergeSeq,
                PostMergeSeq: postMergeSeq,
                PostMergeDigest: postMergeDigest,
                AppliedCount: appliedCount,
                CancelledOccurrenceIds: cancelledOccurrenceIds.ToArray());
        }, cancellationToken).ConfigureAwait(false);

        // S-20: Advance HLC strictly AFTER transaction commits so rolled-back/orphan payloads never pollute local HLC.
        foreach (string remoteHlc in receivedHlcs)
        {
            _hlc.Receive(remoteHlc, now);
        }

        if (result.AppliedCount > 0)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: true,
                originDeviceId: originDeviceId,
                cancelledOccurrenceIds: result.CancelledOccurrenceIds));
        }

        return result;
    }

    private static async Task<string> ComputeDigestOnlyInTxAsync(
        SqliteConnection conn,
        SqliteTransaction? tx,
        CancellationToken ct)
    {
        var tasks = new List<DigestTaskEntry>();
        await using (var cmd = conn.CreateCommand())
        {
            cmd.Transaction = tx;
            cmd.CommandText = "SELECT id, hlc, deleted FROM tasks;";
            await using var r = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            while (await r.ReadAsync(ct).ConfigureAwait(false))
            {
                tasks.Add(new DigestTaskEntry(r.GetString(0), r.GetString(1), r.GetInt64(2) != 0));
            }
        }

        var occurrences = new List<DigestOccurrenceEntry>();
        await using (var cmd = conn.CreateCommand())
        {
            cmd.Transaction = tx;
            cmd.CommandText = "SELECT id, hlc, deleted FROM occurrences;";
            await using var r = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            while (await r.ReadAsync(ct).ConfigureAwait(false))
            {
                occurrences.Add(new DigestOccurrenceEntry(r.GetString(0), r.GetString(1), r.GetInt64(2) != 0));
            }
        }

        var tags = new List<DigestTagEntry>();
        await using (var cmd = conn.CreateCommand())
        {
            cmd.Transaction = tx;
            cmd.CommandText = "SELECT id, hlc, deleted FROM tags;";
            await using var r = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            while (await r.ReadAsync(ct).ConfigureAwait(false))
            {
                tags.Add(new DigestTagEntry(r.GetString(0), r.GetString(1), r.GetInt64(2) != 0));
            }
        }

        var taskTags = new List<DigestTaskTagEntry>();
        await using (var cmd = conn.CreateCommand())
        {
            cmd.Transaction = tx;
            cmd.CommandText = "SELECT task_id, tag_id, hlc, deleted FROM task_tags;";
            await using var r = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            while (await r.ReadAsync(ct).ConfigureAwait(false))
            {
                taskTags.Add(new DigestTaskTagEntry(r.GetString(0), r.GetString(1), r.GetString(2), r.GetInt64(3) != 0));
            }
        }

        var actionLogs = new List<DigestActionLogEntry>();
        await using (var cmd = conn.CreateCommand())
        {
            cmd.Transaction = tx;
            cmd.CommandText = "SELECT id FROM action_logs;";
            await using var r = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            while (await r.ReadAsync(ct).ConfigureAwait(false))
            {
                actionLogs.Add(new DigestActionLogEntry(r.GetString(0)));
            }
        }

        return SyncMergeEngine.ComputeCanonicalDigest(tasks, occurrences, tags, taskTags, actionLogs);
    }

    private static async Task UpsertTaskVerbatimInTxAsync(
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
            )
            ON CONFLICT(id) DO UPDATE SET
                title = excluded.title,
                notes = excluded.notes,
                trigger_type = excluded.trigger_type,
                rrule = excluded.rrule,
                interval_days = excluded.interval_days,
                timer_minutes = excluded.timer_minutes,
                due_at_ms = excluded.due_at_ms,
                time_of_day_minutes = excluded.time_of_day_minutes,
                timezone = excluded.timezone,
                lead_reminders_json = excluded.lead_reminders_json,
                lunar_month = excluded.lunar_month,
                lunar_day = excluded.lunar_day,
                lunar_is_leap = excluded.lunar_is_leap,
                ack_mode = excluded.ack_mode,
                nag_policy_json = excluded.nag_policy_json,
                calendar_mode = excluded.calendar_mode,
                subtasks_json = excluded.subtasks_json,
                archived = excluded.archived,
                created_at_ms = excluded.created_at_ms,
                updated_at_ms = excluded.updated_at_ms,
                hlc = excluded.hlc,
                deleted = excluded.deleted,
                local_seq = excluded.local_seq;
            """;
        BindTaskParameters(cmd, task);
        await cmd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
    }

    private static async Task UpsertOccurrenceVerbatimInTxAsync(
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
            )
            ON CONFLICT(id) DO UPDATE SET
                task_id = excluded.task_id,
                scheduled_at_ms = excluded.scheduled_at_ms,
                state = excluded.state,
                snooze_until_ms = excluded.snooze_until_ms,
                nag_count = excluded.nag_count,
                fired_lead_indices_json = excluded.fired_lead_indices_json,
                next_fire_at_ms = excluded.next_fire_at_ms,
                last_fired_at_ms = excluded.last_fired_at_ms,
                completed_at_ms = excluded.completed_at_ms,
                updated_at_ms = excluded.updated_at_ms,
                hlc = excluded.hlc,
                deleted = excluded.deleted,
                local_seq = excluded.local_seq;
            """;
        BindOccurrenceParameters(cmd, occ);
        await cmd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
    }

    // =========================================================================
    // Internal Transaction Helpers
    // =========================================================================

    private static void NormalizeTaskForSave(TaskItem task, string trimmedTitle)
    {
        task.Title = trimmedTitle;
        task.Notes ??= string.Empty;
        task.Timezone = string.IsNullOrWhiteSpace(task.Timezone)
            ? TimeZoneHelper.GetDefaultIanaTimeZoneId()
            : task.Timezone.Trim();
        task.NagPolicyJson = task.GetNagPolicy().ToJson();
        task.SetLeadReminders(task.GetLeadReminders());
        task.SetSubtasks(task.GetSubtasks());

        if (task.TriggerType == TriggerType.RRule && !string.IsNullOrWhiteSpace(task.RRule))
        {
            string r = task.RRule.Trim();
            if (r.StartsWith("RRULE:", StringComparison.OrdinalIgnoreCase))
            {
                r = r["RRULE:".Length..].Trim();
            }

            task.RRule = r;
        }
    }

    private async Task EnsureInitialOccurrencesInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        TaskItem task,
        long now,
        CancellationToken ct)
    {
        switch (task.TriggerType)
        {
            case TriggerType.Timer:
                // Templates do not auto-create occurrences.
                break;

            case TriggerType.Inbox:
                await InsertOccurrenceIfMissingInTxAsync(conn, tx, task, null, now, ct).ConfigureAwait(false);
                break;

            case TriggerType.Once:
            case TriggerType.Deadline:
                if (task.DueAtMs.HasValue)
                {
                    await InsertOccurrenceIfMissingInTxAsync(conn, tx, task, task.DueAtMs.Value, now, ct).ConfigureAwait(false);
                }
                break;

            case TriggerType.Interval:
                if (!await TaskHasAnyOccurrenceInTxAsync(conn, tx, task.Id, ct).ConfigureAwait(false))
                {
                    long initialMs = task.DueAtMs ?? RecurrenceEngine.ComputeNextIntervalMs(task, now);
                    await InsertOccurrenceIfMissingInTxAsync(conn, tx, task, initialMs, now, ct).ConfigureAwait(false);
                }
                break;

            case TriggerType.RRule:
            case TriggerType.Lunar:
            case TriggerType.Workday:
                IReadOnlyList<long> expanded = RecurrenceEngine.Expand(
                    task,
                    EffectiveExpandStart(task, now - 2 * DayMs),
                    now + 60 * DayMs,
                    _holidays);
                foreach (long ts in expanded)
                {
                    await InsertOccurrenceIfMissingInTxAsync(conn, tx, task, ts, now, ct).ConfigureAwait(false);
                }
                break;
        }
    }

    private static long EffectiveExpandStart(TaskItem task, long windowStartMs)
    {
        if (task.TriggerType is TriggerType.Workday or TriggerType.Lunar && task.CreatedAtMs > 0)
        {
            return Math.Max(windowStartMs, task.CreatedAtMs);
        }

        return windowStartMs;
    }

    private static bool HasScheduleDefinitionChanged(TaskItem previous, TaskItem updated) =>
        previous.TriggerType != updated.TriggerType ||
        previous.DueAtMs != updated.DueAtMs ||
        !string.Equals(previous.RRule, updated.RRule, StringComparison.Ordinal) ||
        previous.IntervalDays != updated.IntervalDays ||
        previous.TimeOfDayMinutes != updated.TimeOfDayMinutes ||
        !string.Equals(previous.Timezone, updated.Timezone, StringComparison.Ordinal) ||
        !string.Equals(previous.LeadRemindersJson, updated.LeadRemindersJson, StringComparison.Ordinal) ||
        previous.LunarMonth != updated.LunarMonth ||
        previous.LunarDay != updated.LunarDay ||
        previous.LunarIsLeap != updated.LunarIsLeap;

    private async Task RestoreOccurrencesOnUnarchiveInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        TaskItem task,
        long now,
        CancellationToken ct)
    {
        if (task.TriggerType == TriggerType.Inbox)
        {
            return;
        }

        var active = new List<Occurrence>();
        await using (var cmd = conn.CreateCommand())
        {
            cmd.Transaction = tx;
            cmd.CommandText = """
                SELECT * FROM occurrences
                WHERE task_id = $taskId AND deleted = 0 AND state IN ('pending', 'fired', 'snoozed');
                """;
            cmd.Parameters.AddWithValue("$taskId", task.Id);
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            while (await reader.ReadAsync(ct).ConfigureAwait(false))
            {
                active.Add(ReadOccurrence(reader));
            }
        }

        foreach (Occurrence occ in active)
        {
            long? restoredNextFire = occ.State switch
            {
                OccurrenceState.Pending => ComputePendingNextFirePreservingSnooze(task, occ, now),
                OccurrenceState.Snoozed => occ.SnoozeUntilMs ?? occ.ScheduledAtMs,
                OccurrenceState.Fired when task.AckMode != AckMode.Notify =>
                    now + task.GetNagPolicy().IntervalMinutes * 60_000L,
                _ => null
            };

            if (occ.NextFireAtMs != restoredNextFire)
            {
                occ.NextFireAtMs = restoredNextFire;
                occ.UpdatedAtMs = now;
                occ.Hlc = _hlc.Tick(now);
                occ.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
                await UpdateOccurrenceRowAsync(conn, tx, occ, ct).ConfigureAwait(false);
            }
        }
    }

    private static long? ComputePendingNextFirePreservingSnooze(TaskItem task, Occurrence occ, long now)
    {
        long? computed = ReminderStateMachine.ComputeInitialNextFireAt(
            task,
            occ.ScheduledAtMs,
            now,
            occ.GetFiredLeadIndices());

        if (occ.SnoozeUntilMs.HasValue && occ.SnoozeUntilMs.Value > now)
        {
            return computed.HasValue
                ? Math.Min(computed.Value, occ.SnoozeUntilMs.Value)
                : occ.SnoozeUntilMs.Value;
        }

        return computed;
    }

    private async Task ReconcileOccurrencesAfterTaskEditInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        TaskItem task,
        long now,
        List<string> cancelledIds,
        CancellationToken ct)
    {
        // S-03 (3): Load ALL non-deleted active occurrences (pending, fired, snoozed), not only pending.
        var existingActive = new List<Occurrence>();
        await using (var cmd = conn.CreateCommand())
        {
            cmd.Transaction = tx;
            cmd.CommandText = """
                SELECT * FROM occurrences
                WHERE task_id = $taskId AND deleted = 0 AND state IN ('pending', 'fired', 'snoozed');
                """;
            cmd.Parameters.AddWithValue("$taskId", task.Id);
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            while (await reader.ReadAsync(ct).ConfigureAwait(false))
            {
                existingActive.Add(ReadOccurrence(reader));
            }
        }

        if (task.TriggerType is TriggerType.Once or TriggerType.Deadline)
        {
            string? targetId = task.DueAtMs.HasValue
                ? RecurrenceEngine.MakeOccurrenceId(task.Id, task.TriggerType, task.DueAtMs.Value)
                : null;

            foreach (Occurrence occ in existingActive)
            {
                if (!string.Equals(occ.Id, targetId, StringComparison.Ordinal))
                {
                    await SoftDeleteOccurrenceInTxAsync(conn, tx, occ.Id, now, ct).ConfigureAwait(false);
                    cancelledIds.Add(occ.Id);
                }
                else if (task.DueAtMs.HasValue && occ.State == OccurrenceState.Pending)
                {
                    // S-03 (4): Recompute NextFireAtMs while preserving any active future SnoozeUntilMs.
                    long? newNextFire = ComputePendingNextFirePreservingSnooze(task, occ, now);
                    if (occ.NextFireAtMs != newNextFire)
                    {
                        occ.NextFireAtMs = newNextFire;
                        occ.UpdatedAtMs = now;
                        occ.Hlc = _hlc.Tick(now);
                        occ.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
                        await UpdateOccurrenceRowAsync(conn, tx, occ, ct).ConfigureAwait(false);
                    }
                }
            }

            if (task.DueAtMs.HasValue)
            {
                // S-03 (2): Resurrect tombstoned occurrence if task was rescheduled back (A -> B -> A).
                await InsertOrResurrectOccurrenceInTxAsync(conn, tx, task, task.DueAtMs.Value, now, ct).ConfigureAwait(false);
            }

            return;
        }

        if (task.TriggerType is TriggerType.RRule or TriggerType.Lunar or TriggerType.Workday)
        {
            IReadOnlyList<long> desired = RecurrenceEngine.Expand(
                task,
                EffectiveExpandStart(task, now - 2 * DayMs),
                now + 60 * DayMs,
                _holidays);
            var desiredIds = desired
                .Select(ts => RecurrenceEngine.MakeOccurrenceId(task.Id, task.TriggerType, ts))
                .ToHashSet(StringComparer.Ordinal);

            // Soft-delete obsolete future active occurrences.
            foreach (Occurrence occ in existingActive)
            {
                if (occ.ScheduledAtMs.HasValue && occ.ScheduledAtMs.Value > now && !desiredIds.Contains(occ.Id))
                {
                    await SoftDeleteOccurrenceInTxAsync(conn, tx, occ.Id, now, ct).ConfigureAwait(false);
                    cancelledIds.Add(occ.Id);
                }
            }

            foreach (long ts in desired)
            {
                await InsertOrResurrectOccurrenceInTxAsync(conn, tx, task, ts, now, ct).ConfigureAwait(false);
            }

            return;
        }

        if (task.TriggerType == TriggerType.Interval)
        {
            if (existingActive.Count == 0 && !await TaskHasActiveOccurrenceInTxAsync(conn, tx, task.Id, ct).ConfigureAwait(false))
            {
                long nextMs = task.DueAtMs ?? RecurrenceEngine.ComputeNextIntervalMs(task, now);
                await InsertOrResurrectOccurrenceInTxAsync(conn, tx, task, nextMs, now, ct).ConfigureAwait(false);
            }
            return;
        }

        if (task.TriggerType == TriggerType.Inbox)
        {
            foreach (Occurrence occ in existingActive)
            {
                if (!string.Equals(occ.Id, RecurrenceEngine.MakeOccurrenceId(task.Id, TriggerType.Inbox, null), StringComparison.Ordinal))
                {
                    await SoftDeleteOccurrenceInTxAsync(conn, tx, occ.Id, now, ct).ConfigureAwait(false);
                    cancelledIds.Add(occ.Id);
                }
            }

            await InsertOrResurrectOccurrenceInTxAsync(conn, tx, task, null, now, ct).ConfigureAwait(false);
        }
    }

    private async Task<Occurrence?> ScheduleNextIntervalOccurrenceInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        TaskItem task,
        long anchorMs,
        CancellationToken ct)
    {
        long nextMs = RecurrenceEngine.ComputeNextIntervalMs(task, anchorMs);
        string nextId = RecurrenceEngine.MakeOccurrenceId(task.Id, TriggerType.Interval, nextMs);
        if (await OccurrenceExistsInTxAsync(conn, tx, nextId, ct).ConfigureAwait(false))
        {
            return await GetOccurrenceByIdInTxAsync(conn, tx, nextId, ct).ConfigureAwait(false);
        }

        var nextOcc = new Occurrence
        {
            Id = nextId,
            TaskId = task.Id,
            ScheduledAtMs = nextMs,
            State = OccurrenceState.Pending,
            SnoozeUntilMs = null,
            NagCount = 0,
            FiredLeadIndicesJson = "[]",
            NextFireAtMs = nextMs,
            LastFiredAtMs = null,
            CompletedAtMs = null,
            UpdatedAtMs = anchorMs,
            Hlc = _hlc.Tick(anchorMs),
            Deleted = false,
            LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false)
        };

        await InsertOccurrenceRowAsync(conn, tx, nextOcc, ct).ConfigureAwait(false);
        return nextOcc;
    }

    private async Task<bool> InsertOccurrenceIfMissingInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        TaskItem task,
        long? scheduledAtMs,
        long now,
        CancellationToken ct)
    {
        string occId = RecurrenceEngine.MakeOccurrenceId(task.Id, task.TriggerType, scheduledAtMs);
        if (await OccurrenceExistsInTxAsync(conn, tx, occId, ct).ConfigureAwait(false))
        {
            // Strict spec/recurrence.md §1 rule: NEVER overwrite or duplicate an existing occurrence (even if done/skipped/snoozed/missed/deleted).
            return false;
        }

        long? nextFire = ReminderStateMachine.ComputeInitialNextFireAt(task, scheduledAtMs, now);
        var occ = new Occurrence
        {
            Id = occId,
            TaskId = task.Id,
            ScheduledAtMs = scheduledAtMs,
            State = OccurrenceState.Pending,
            SnoozeUntilMs = null,
            NagCount = 0,
            FiredLeadIndicesJson = "[]",
            NextFireAtMs = nextFire,
            LastFiredAtMs = null,
            CompletedAtMs = null,
            UpdatedAtMs = now,
            Hlc = _hlc.Tick(now),
            Deleted = false,
            LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false)
        };

        await InsertOccurrenceRowAsync(conn, tx, occ, ct).ConfigureAwait(false);
        return true;
    }

    private async Task<bool> InsertOrResurrectOccurrenceInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        TaskItem task,
        long? scheduledAtMs,
        long now,
        CancellationToken ct)
    {
        string occId = RecurrenceEngine.MakeOccurrenceId(task.Id, task.TriggerType, scheduledAtMs);
        Occurrence? existing = await GetOccurrenceByIdInTxAsync(conn, tx, occId, ct).ConfigureAwait(false);
        if (existing is not null && !existing.Deleted)
        {
            return false;
        }

        long? nextFire = ReminderStateMachine.ComputeInitialNextFireAt(task, scheduledAtMs, now);
        var occ = new Occurrence
        {
            Id = occId,
            TaskId = task.Id,
            ScheduledAtMs = scheduledAtMs,
            State = OccurrenceState.Pending,
            SnoozeUntilMs = null,
            NagCount = 0,
            FiredLeadIndicesJson = "[]",
            NextFireAtMs = nextFire,
            LastFiredAtMs = null,
            CompletedAtMs = null,
            UpdatedAtMs = now,
            Hlc = _hlc.Tick(now),
            Deleted = false,
            LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false)
        };

        if (existing is not null)
        {
            await UpdateOccurrenceRowAsync(conn, tx, occ, ct).ConfigureAwait(false);
        }
        else
        {
            await InsertOccurrenceRowAsync(conn, tx, occ, ct).ConfigureAwait(false);
        }

        return true;
    }

    private async Task<List<string>> ClearFutureFiresForTaskInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string taskId,
        long now,
        CancellationToken ct)
    {
        var ids = new List<string>();
        await using (var sel = conn.CreateCommand())
        {
            sel.Transaction = tx;
            sel.CommandText = """
                SELECT id FROM occurrences
                WHERE task_id = $taskId AND deleted = 0 AND next_fire_at_ms IS NOT NULL;
                """;
            sel.Parameters.AddWithValue("$taskId", taskId);
            await using var reader = await sel.ExecuteReaderAsync(ct).ConfigureAwait(false);
            while (await reader.ReadAsync(ct).ConfigureAwait(false))
            {
                ids.Add(reader.GetString(0));
            }
        }

        foreach (string id in ids)
        {
            string hlc = _hlc.Tick(now);
            long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
            await using var upd = conn.CreateCommand();
            upd.Transaction = tx;
            upd.CommandText = """
                UPDATE occurrences
                SET next_fire_at_ms = NULL, updated_at_ms = $now, hlc = $hlc, local_seq = $seq
                WHERE id = $id;
                """;
            upd.Parameters.AddWithValue("$now", now);
            upd.Parameters.AddWithValue("$hlc", hlc);
            upd.Parameters.AddWithValue("$seq", seq);
            upd.Parameters.AddWithValue("$id", id);
            await upd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
        }

        return ids;
    }

    private async Task SoftDeleteOccurrenceInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string occurrenceId,
        long now,
        CancellationToken ct)
    {
        string hlc = _hlc.Tick(now);
        long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);

        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = """
            UPDATE occurrences
            SET deleted = 1, next_fire_at_ms = NULL, updated_at_ms = $now, hlc = $hlc, local_seq = $seq
            WHERE id = $id;
            """;
        cmd.Parameters.AddWithValue("$now", now);
        cmd.Parameters.AddWithValue("$hlc", hlc);
        cmd.Parameters.AddWithValue("$seq", seq);
        cmd.Parameters.AddWithValue("$id", occurrenceId);
        await cmd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
    }

    private async Task ReconcileTaskTagsInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string taskId,
        IReadOnlyList<string> desiredTagIds,
        long now,
        CancellationToken ct)
    {
        var desired = new HashSet<string>(desiredTagIds.Where(x => !string.IsNullOrWhiteSpace(x)), StringComparer.Ordinal);
        var existing = new Dictionary<string, bool>(StringComparer.Ordinal);

        await using (var sel = conn.CreateCommand())
        {
            sel.Transaction = tx;
            sel.CommandText = "SELECT tag_id, deleted FROM task_tags WHERE task_id = $taskId;";
            sel.Parameters.AddWithValue("$taskId", taskId);
            await using var reader = await sel.ExecuteReaderAsync(ct).ConfigureAwait(false);
            while (await reader.ReadAsync(ct).ConfigureAwait(false))
            {
                existing[reader.GetString(0)] = reader.GetInt64(1) != 0;
            }
        }

        // Upsert desired tags
        foreach (string tagId in desired)
        {
            if (existing.TryGetValue(tagId, out bool isDeleted) && !isDeleted)
            {
                continue;
            }

            string hlc = _hlc.Tick(now);
            long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = """
                INSERT INTO task_tags (task_id, tag_id, hlc, deleted, local_seq)
                VALUES ($taskId, $tagId, $hlc, 0, $seq)
                ON CONFLICT(task_id, tag_id) DO UPDATE SET deleted = 0, hlc = $hlc, local_seq = $seq;
                """;
            cmd.Parameters.AddWithValue("$taskId", taskId);
            cmd.Parameters.AddWithValue("$tagId", tagId);
            cmd.Parameters.AddWithValue("$hlc", hlc);
            cmd.Parameters.AddWithValue("$seq", seq);
            await cmd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
        }

        // Soft-delete removed tags
        foreach (var (tagId, isDeleted) in existing)
        {
            if (isDeleted || desired.Contains(tagId))
            {
                continue;
            }

            string hlc = _hlc.Tick(now);
            long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = """
                UPDATE task_tags SET deleted = 1, hlc = $hlc, local_seq = $seq
                WHERE task_id = $taskId AND tag_id = $tagId;
                """;
            cmd.Parameters.AddWithValue("$taskId", taskId);
            cmd.Parameters.AddWithValue("$tagId", tagId);
            cmd.Parameters.AddWithValue("$hlc", hlc);
            cmd.Parameters.AddWithValue("$seq", seq);
            await cmd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
        }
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
