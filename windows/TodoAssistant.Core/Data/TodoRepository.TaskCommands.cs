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
}
