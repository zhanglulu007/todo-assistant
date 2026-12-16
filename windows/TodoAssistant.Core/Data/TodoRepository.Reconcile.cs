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
            long targetMs = task.DueAtMs ?? RecurrenceEngine.ComputeNextIntervalMs(task, now);
            string targetId = RecurrenceEngine.MakeOccurrenceId(task.Id, TriggerType.Interval, targetMs);

            // If user changed TriggerType to Interval or explicitly changed DueAtMs, retire mismatched active occurrences.
            bool hasMatchingActive = false;
            foreach (Occurrence occ in existingActive)
            {
                bool shouldKeep = task.DueAtMs.HasValue
                    ? string.Equals(occ.Id, targetId, StringComparison.Ordinal)
                    : !string.Equals(occ.Id, RecurrenceEngine.MakeOccurrenceId(task.Id, TriggerType.Inbox, null), StringComparison.Ordinal) &&
                      occ.ScheduledAtMs.HasValue;

                if (shouldKeep && !hasMatchingActive)
                {
                    hasMatchingActive = true;
                    if (occ.State == OccurrenceState.Pending)
                    {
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
                else
                {
                    await SoftDeleteOccurrenceInTxAsync(conn, tx, occ.Id, now, ct).ConfigureAwait(false);
                    cancelledIds.Add(occ.Id);
                }
            }

            if (!hasMatchingActive)
            {
                await InsertOrResurrectOccurrenceInTxAsync(conn, tx, task, targetMs, now, ct).ConfigureAwait(false);
            }

            return;
        }

        if (task.TriggerType == TriggerType.Timer)
        {
            // Timer templates never auto-schedule occurrences; clean up any stale non-timer occurrences on type conversion.
            foreach (Occurrence occ in existingActive)
            {
                await SoftDeleteOccurrenceInTxAsync(conn, tx, occ.Id, now, ct).ConfigureAwait(false);
                cancelledIds.Add(occ.Id);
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
        Occurrence? existing = await GetOccurrenceByIdInTxAsync(conn, tx, nextId, ct).ConfigureAwait(false);
        if (existing is not null)
        {
            // P0-5: If an earlier Undo soft-deleted this deterministic occurrence slot (deleted=1),
            // resurrect it in-place with a fresh monotonic HLC so same-day Undo -> Re-complete never orphans the task.
            // If an active non-deleted occurrence already occupies this slot, do not overwrite or mark it as newly created.
            if (!existing.Deleted)
            {
                return null;
            }

            existing.State = OccurrenceState.Pending;
            existing.SnoozeUntilMs = null;
            existing.NagCount = 0;
            existing.FiredLeadIndicesJson = "[]";
            existing.NextFireAtMs = nextMs;
            existing.LastFiredAtMs = null;
            existing.CompletedAtMs = null;
            existing.UpdatedAtMs = anchorMs;
            existing.Hlc = _hlc.Tick(anchorMs);
            existing.Deleted = false;
            existing.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
            await UpdateOccurrenceRowAsync(conn, tx, existing, ct).ConfigureAwait(false);
            return existing;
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

}
