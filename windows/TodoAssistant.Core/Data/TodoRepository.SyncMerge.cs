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
                // P1-6: Validate HLC format BEFORE writing so malformed payloads roll back cleanly.
                _ = HlcClock.Parse(remote.Hlc);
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
                _ = HlcClock.Parse(remote.Hlc);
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
                _ = HlcClock.Parse(remote.Hlc);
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
                _ = HlcClock.Parse(remote.Hlc);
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

}
