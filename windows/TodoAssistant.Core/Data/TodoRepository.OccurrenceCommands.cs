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

    private async Task<bool> MaybeSoftDeleteAdhocTaskInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        TaskItem task,
        long now,
        CancellationToken cancellationToken)
    {
        if (task.Deleted || !await IsAdhocTimerTaskInTxAsync(conn, tx, task.Id, cancellationToken).ConfigureAwait(false))
        {
            return false;
        }

        task.Deleted = true;
        task.UpdatedAtMs = now;
        task.Hlc = _hlc.Tick(now);
        task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
        await UpsertTaskVerbatimInTxAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);
        return true;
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
            Occurrence previousSnapshot = occ.Clone();

            OccurrenceTransitionResult transition = ReminderStateMachine.OnDone(occ, now);
            if (transition.LogAction is null)
            {
                // N-18 idempotent no-op: do not stamp HLC, log, or duplicate next interval.
                return new OccurrenceActionResult(occ, null, null);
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
            bool autoDeletedAdhoc = await MaybeSoftDeleteAdhocTaskInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);

            var undoToken = new OccurrenceUndoToken(
                Previous: previousSnapshot,
                FromAction: "done",
                CreatedIntervalOccurrenceId: nextIntervalOcc?.Id,
                AutoDeletedAdhocTaskId: autoDeletedAdhoc ? task.Id : null);

            return new OccurrenceActionResult(updated, nextIntervalOcc, undoToken);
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
            Occurrence previousSnapshot = occ.Clone();

            OccurrenceTransitionResult transition = ReminderStateMachine.OnSkip(occ, now);
            if (transition.LogAction is null)
            {
                return new OccurrenceActionResult(occ, null, null);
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
            bool autoDeletedAdhoc = await MaybeSoftDeleteAdhocTaskInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);

            var undoToken = new OccurrenceUndoToken(
                Previous: previousSnapshot,
                FromAction: "skip",
                CreatedIntervalOccurrenceId: nextIntervalOcc?.Id,
                AutoDeletedAdhocTaskId: autoDeletedAdhoc ? task.Id : null);

            return new OccurrenceActionResult(updated, nextIntervalOcc, undoToken);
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
                // P1-2: Evaluate deferral against whether the NEXT scheduled fire itself is a lead reminder,
                // so a suppressed deadline lead fire never defers a main AckMode.Alarm dueAtMs past Quiet Hours.
                bool nextFireIsLead = task.TriggerType == TriggerType.Deadline &&
                    next.ScheduledAtMs.HasValue &&
                    next.NextFireAtMs.Value < next.ScheduledAtMs.Value;

                next.NextFireAtMs = QuietHoursEngine.ComputeDeferredNextFireMs(
                    now,
                    next.NextFireAtMs,
                    tz,
                    task.AckMode,
                    nextFireIsLead,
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

}
