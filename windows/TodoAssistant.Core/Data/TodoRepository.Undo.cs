using System.Globalization;
using System.Text.Json;
using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Undo;

namespace TodoAssistant.Core.Data;

public sealed partial class TodoRepository
{
    // =========================================================================
    // E-02b / I-09b: Snapshot-Based UndoToken Producers
    // =========================================================================

    public async Task<(Occurrence Updated, OccurrenceUndoToken? UndoToken)> SnoozeOccurrenceWithUndoAsync(
        string occurrenceId,
        long snoozeUntilMs,
        long? nowMs = null,
        int? snoozeMinutes = null,
        CancellationToken cancellationToken = default)
    {
        return await SnoozeOccurrenceWithUndoInternalAsync(
            occurrenceId, nowMs, snoozeMinutes, _ => snoozeUntilMs, cancellationToken).ConfigureAwait(false);
    }

    public async Task<(Occurrence Updated, OccurrenceUndoToken? UndoToken)> ExtendOccurrenceMinutesWithUndoAsync(
        string occurrenceId,
        int minutes,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        int clampedMinutes = Math.Max(1, minutes);
        long addMs = clampedMinutes * 60_000L;
        long now = NowMs(nowMs);

        return await SnoozeOccurrenceWithUndoInternalAsync(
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

    private async Task<(Occurrence Updated, OccurrenceUndoToken? UndoToken)> SnoozeOccurrenceWithUndoInternalAsync(
        string occurrenceId,
        long? nowMs,
        int? snoozeMinutes,
        Func<Occurrence, long> computeTargetMs,
        CancellationToken cancellationToken)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(occurrenceId);
        long now = NowMs(nowMs);

        bool changed = false;
        (Occurrence Updated, OccurrenceUndoToken? UndoToken) res = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            (Occurrence occ, TaskItem task) = await GetOccurrenceAndTaskRequiredInTxAsync(conn, tx, occurrenceId, cancellationToken).ConfigureAwait(false);
            Occurrence prevSnapshot = occ.Clone();

            long snoozeUntilMs = computeTargetMs(occ);
            OccurrenceTransitionResult transition = ReminderStateMachine.OnSnooze(occ, task, snoozeUntilMs, now);
            if (transition.LogAction is null)
            {
                return (occ, (OccurrenceUndoToken?)null);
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

            return (next, (OccurrenceUndoToken?)new OccurrenceUndoToken(prevSnapshot, FromAction: "snooze"));
        }, cancellationToken).ConfigureAwait(false);

        if (changed)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: [occurrenceId]));
        }

        return res;
    }

    public async Task<(Occurrence Updated, OccurrenceUndoToken UndoToken)> ReopenOccurrenceWithUndoAsync(
        string occurrenceId,
        long? nowMs = null,
        CancellationToken cancellationToken = default,
        bool isUndo = false)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(occurrenceId);
        long now = NowMs(nowMs);

        (Occurrence Updated, OccurrenceUndoToken Token) res = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            (Occurrence occ, TaskItem task) = await GetOccurrenceAndTaskRequiredInTxAsync(conn, tx, occurrenceId, cancellationToken).ConfigureAwait(false);
            Occurrence prevSnapshot = occ.Clone();
            OccurrenceState prevState = occ.State;

            OccurrenceTransitionResult transition = ReminderStateMachine.OnReopen(occ, task, now);
            Occurrence next = transition.Updated;
            next.Hlc = _hlc.Tick(now);
            next.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            await UpdateOccurrenceRowAsync(conn, tx, next, cancellationToken).ConfigureAwait(false);
            if (transition.LogAction.HasValue)
            {
                string payload = JsonSerializer.Serialize(
                    new ActionLogPayload(Undo: isUndo ? true : null, From: prevState.ToWireString()),
                    DomainJsonContext.Default.ActionLogPayload);
                await InsertActionLogInTxAsync(conn, tx, next.Id, task.Id, transition.LogAction.Value, now, payload, cancellationToken).ConfigureAwait(false);
            }

            if (task.Deleted && await IsAdhocTimerTaskInTxAsync(conn, tx, task.Id, cancellationToken).ConfigureAwait(false))
            {
                task.Deleted = false;
                task.UpdatedAtMs = now;
                task.Hlc = _hlc.Tick(now);
                task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await UpsertTaskVerbatimInTxAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);
            }

            return (next, new OccurrenceUndoToken(prevSnapshot, FromAction: "reopen"));
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged();
        return res;
    }

    public async Task<TaskDeleteUndoToken?> SoftDeleteTaskWithUndoAsync(
        string taskId,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(taskId);
        long now = NowMs(nowMs);

        var cancelledIds = new List<string>();
        TaskDeleteUndoToken? token = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            TaskItem? existing = await GetTaskByIdInTxAsync(conn, tx, taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
            if (existing is null || existing.Deleted)
            {
                return null;
            }

            List<Occurrence> activeOccs = await GetNonDeletedOccurrencesForTaskInTxAsync(conn, tx, taskId, cancellationToken).ConfigureAwait(false);
            List<string> activeTagIds = await GetActiveTagIdsForTaskInTxAsync(conn, tx, taskId, cancellationToken).ConfigureAwait(false);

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

            foreach (Occurrence occ in activeOccs)
            {
                cancelledIds.Add(occ.Id);
                await SoftDeleteOccurrenceInTxAsync(conn, tx, occ.Id, now, cancellationToken).ConfigureAwait(false);
            }

            await ReconcileTaskTagsInTxAsync(conn, tx, taskId, [], now, cancellationToken).ConfigureAwait(false);

            return new TaskDeleteUndoToken(
                TaskId: taskId,
                PreviousOccurrenceIds: activeOccs.Select(o => o.Id).ToArray(),
                PreviousTagIds: activeTagIds,
                PreviousOccurrences: activeOccs.Select(o => o.Clone()).ToArray());
        }, cancellationToken).ConfigureAwait(false);

        if (token is not null)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: cancelledIds));
        }

        return token;
    }

    public async Task<TaskArchiveUndoToken?> SetTaskArchivedWithUndoAsync(
        string taskId,
        bool archived,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(taskId);
        TaskItem? existing = await GetTaskByIdAsync(taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
        if (existing is null || existing.Archived == archived)
        {
            return null;
        }

        bool prevArchived = existing.Archived;
        await SetTaskArchivedAsync(taskId, archived, nowMs, cancellationToken).ConfigureAwait(false);
        return new TaskArchiveUndoToken(taskId, prevArchived);
    }

    public async Task<(TaskItem? Updated, InboxScheduleUndoToken? UndoToken)> ScheduleInboxTaskWithUndoAsync(
        string taskId,
        long dueAtMs,
        AckMode? ackMode = null,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(taskId);
        TaskItem? existing = await GetTaskByIdAsync(taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
        if (existing is null)
        {
            return (null, null);
        }

        TaskItem prevTask = existing.Clone();
        IReadOnlyList<Occurrence> prevOccs = (await GetOccurrencesForTaskAsync(taskId, includeDeleted: false, cancellationToken: cancellationToken).ConfigureAwait(false))
            .Select(o => o.Clone())
            .ToArray();

        TaskItem? updated = await ScheduleInboxTaskAsync(taskId, dueAtMs, ackMode, nowMs, cancellationToken).ConfigureAwait(false);
        if (updated is null)
        {
            return (null, null);
        }

        return (updated, new InboxScheduleUndoToken(taskId, prevTask, prevOccs));
    }

    public async Task<UndoToken?> RescheduleOccurrenceWithUndoAsync(
        string occurrenceId,
        long targetMs,
        bool alsoUpdateTaskDueTime,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(occurrenceId);
        long now = NowMs(nowMs);

        OccurrenceWithTask? target = await GetOccurrenceWithTaskAsync(occurrenceId, cancellationToken).ConfigureAwait(false);
        if (target is null)
        {
            return null;
        }

        if (alsoUpdateTaskDueTime && target.Task.TriggerType is TriggerType.Once or TriggerType.Deadline)
        {
            TaskItem prevTask = target.Task.Clone();
            IReadOnlyList<Occurrence> prevOccs = (await GetOccurrencesForTaskAsync(target.Task.Id, includeDeleted: false, cancellationToken: cancellationToken).ConfigureAwait(false))
                .Select(o => o.Clone())
                .ToArray();

            TaskItem updatedTask = target.Task.Clone();
            updatedTask.DueAtMs = targetMs;
            TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(updatedTask.Timezone);
            DateTimeOffset zoned = TimeZoneHelper.UtcMsToZoned(targetMs, tz);
            updatedTask.TimeOfDayMinutes = zoned.Hour * 60 + zoned.Minute;
            await UpdateTaskAsync(updatedTask, tagIds: null, nowMs: now, cancellationToken: cancellationToken).ConfigureAwait(false);

            return new TaskRescheduleUndoToken(target.Task.Id, prevTask, prevOccs);
        }

        (_, OccurrenceUndoToken? snoozeToken) = await SnoozeOccurrenceWithUndoAsync(
            occurrenceId, targetMs, nowMs: now, cancellationToken: cancellationToken).ConfigureAwait(false);
        return snoozeToken;
    }

    public async Task<TagDeleteUndoToken?> SoftDeleteTagWithUndoAsync(
        string tagId,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(tagId);
        IReadOnlyList<TagItem> allTags = await GetTagsAsync(cancellationToken).ConfigureAwait(false);
        TagItem? existing = allTags.FirstOrDefault(t => string.Equals(t.Id, tagId, StringComparison.Ordinal));
        if (existing is null)
        {
            return null;
        }

        IReadOnlyList<string> linkedTaskIds = await GetTaskIdsForTagAsync(tagId, cancellationToken).ConfigureAwait(false);
        await SoftDeleteTagAsync(tagId, nowMs, cancellationToken).ConfigureAwait(false);
        return new TagDeleteUndoToken(existing.Clone(), linkedTaskIds);
    }

    public async Task<(int CompletedCount, BatchUndoToken? UndoToken)> MarkMultipleDoneWithUndoAsync(
        IEnumerable<string> occurrenceIds,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        List<string> distinctIds = occurrenceIds.Where(id => !string.IsNullOrWhiteSpace(id)).Distinct(StringComparer.Ordinal).ToList();
        if (distinctIds.Count == 0)
        {
            return (0, null);
        }

        long now = NowMs(nowMs);
        var cancelledIds = new List<string>();
        List<UndoToken> tokens = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            var list = new List<UndoToken>();
            foreach (string occId in distinctIds)
            {
                Occurrence? occ = await GetOccurrenceByIdInTxAsync(conn, tx, occId, cancellationToken).ConfigureAwait(false);
                if (occ is null || occ.Deleted) continue;
                TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, occ.TaskId, includeDeleted: true, cancellationToken).ConfigureAwait(false);
                if (task is null) continue;

                Occurrence prevSnapshot = occ.Clone();
                OccurrenceTransitionResult transition = ReminderStateMachine.OnDone(occ, now);
                if (transition.LogAction is null) continue;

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

                bool autoDeletedAdhoc = await MaybeSoftDeleteAdhocTaskInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);
                cancelledIds.Add(updated.Id);
                list.Add(new OccurrenceUndoToken(prevSnapshot, "done", nextIntervalOcc?.Id, autoDeletedAdhoc ? task.Id : null));
            }

            return list;
        }, cancellationToken).ConfigureAwait(false);

        if (tokens.Count > 0)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: cancelledIds));
        }

        return (tokens.Count, tokens.Count > 0 ? new BatchUndoToken(tokens) : null);
    }

    public async Task<(OccurrenceActionResult? Primary, int SkippedCount, BatchUndoToken? UndoToken)> MarkMultipleSkippedWithUndoAsync(
        IEnumerable<string> occurrenceIds,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        List<string> distinctIds = occurrenceIds.Where(id => !string.IsNullOrWhiteSpace(id)).Distinct(StringComparer.Ordinal).ToList();
        if (distinctIds.Count == 0)
        {
            return (null, 0, null);
        }

        long now = NowMs(nowMs);
        var cancelledIds = new List<string>();
        OccurrenceActionResult? primary = null;

        List<UndoToken> tokens = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            var list = new List<UndoToken>();
            foreach (string occId in distinctIds)
            {
                Occurrence? occ = await GetOccurrenceByIdInTxAsync(conn, tx, occId, cancellationToken).ConfigureAwait(false);
                if (occ is null || occ.Deleted) continue;
                TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, occ.TaskId, includeDeleted: true, cancellationToken).ConfigureAwait(false);
                if (task is null) continue;

                Occurrence prevSnapshot = occ.Clone();
                OccurrenceTransitionResult transition = ReminderStateMachine.OnSkip(occ, now);
                if (transition.LogAction is null) continue;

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

                bool autoDeletedAdhoc = await MaybeSoftDeleteAdhocTaskInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);
                var token = new OccurrenceUndoToken(prevSnapshot, "skip", nextIntervalOcc?.Id, autoDeletedAdhoc ? task.Id : null);
                primary ??= new OccurrenceActionResult(updated, nextIntervalOcc, token);
                cancelledIds.Add(updated.Id);
                list.Add(token);
            }

            return list;
        }, cancellationToken).ConfigureAwait(false);

        if (tokens.Count > 0)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: cancelledIds));
        }

        return (primary, tokens.Count, tokens.Count > 0 ? new BatchUndoToken(tokens) : null);
    }

    public async Task<(int SnoozedCount, BatchUndoToken? UndoToken)> SnoozeMultipleWithUndoAsync(
        IEnumerable<string> occurrenceIds,
        long snoozeUntilMs,
        long? nowMs = null,
        int? snoozeMinutes = null,
        CancellationToken cancellationToken = default)
    {
        List<string> distinctIds = occurrenceIds.Where(id => !string.IsNullOrWhiteSpace(id)).Distinct(StringComparer.Ordinal).ToList();
        if (distinctIds.Count == 0)
        {
            return (0, null);
        }

        long now = NowMs(nowMs);
        var cancelledIds = new List<string>();
        List<UndoToken> tokens = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            var list = new List<UndoToken>();
            foreach (string occId in distinctIds)
            {
                Occurrence? occ = await GetOccurrenceByIdInTxAsync(conn, tx, occId, cancellationToken).ConfigureAwait(false);
                if (occ is null || occ.Deleted) continue;
                TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, occ.TaskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
                if (task is null) continue;

                Occurrence prevSnapshot = occ.Clone();
                OccurrenceTransitionResult transition = ReminderStateMachine.OnSnooze(occ, task, snoozeUntilMs, now);
                if (transition.LogAction is null) continue;

                Occurrence next = transition.Updated;
                next.Hlc = _hlc.Tick(now);
                next.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await UpdateOccurrenceRowAsync(conn, tx, next, cancellationToken).ConfigureAwait(false);

                string payload = JsonSerializer.Serialize(
                    new ActionLogPayload(SnoozeMinutes: snoozeMinutes, SnoozeUntilMs: snoozeUntilMs),
                    DomainJsonContext.Default.ActionLogPayload);
                await InsertActionLogInTxAsync(conn, tx, next.Id, task.Id, ActionLogType.Snooze, now, payload, cancellationToken).ConfigureAwait(false);

                cancelledIds.Add(next.Id);
                list.Add(new OccurrenceUndoToken(prevSnapshot, "snooze"));
            }

            return list;
        }, cancellationToken).ConfigureAwait(false);

        if (tokens.Count > 0)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: cancelledIds));
        }

        return (tokens.Count, tokens.Count > 0 ? new BatchUndoToken(tokens) : null);
    }

    public async Task<(int CompletedCount, BatchUndoToken? UndoToken)> BatchCompleteTasksWithUndoAsync(
        IReadOnlyList<string> taskIds,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        List<string> distinctIds = taskIds.Where(id => !string.IsNullOrWhiteSpace(id)).Distinct(StringComparer.Ordinal).ToList();
        if (distinctIds.Count == 0) return (0, null);

        long now = NowMs(nowMs);
        var cancelledIds = new List<string>();
        List<UndoToken> tokens = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            Dictionary<string, Occurrence> nextMap = await LoadNextActiveOccurrenceByTaskIdsAsync(conn, distinctIds, cancellationToken).ConfigureAwait(false);
            var list = new List<UndoToken>();

            foreach (string taskId in distinctIds)
            {
                if (!nextMap.TryGetValue(taskId, out Occurrence? occ)) continue;
                TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
                if (task is null || task.Deleted || task.Archived || task.TriggerType == TriggerType.Timer) continue;

                Occurrence prevSnapshot = occ.Clone();
                OccurrenceTransitionResult transition = ReminderStateMachine.OnDone(occ, now);
                if (transition.LogAction is null) continue;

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

                bool autoDeletedAdhoc = await MaybeSoftDeleteAdhocTaskInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);
                cancelledIds.Add(updated.Id);
                list.Add(new OccurrenceUndoToken(prevSnapshot, "done", nextIntervalOcc?.Id, autoDeletedAdhoc ? task.Id : null));
            }

            return list;
        }, cancellationToken).ConfigureAwait(false);

        if (tokens.Count > 0)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: cancelledIds));
        }

        return (tokens.Count, tokens.Count > 0 ? new BatchUndoToken(tokens) : null);
    }

    public async Task<(int SnoozedCount, BatchUndoToken? UndoToken)> BatchSnoozeTasksWithUndoAsync(
        IReadOnlyList<string> taskIds,
        long snoozeUntilMs,
        int? snoozeMinutes = null,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        List<string> distinctIds = taskIds.Where(id => !string.IsNullOrWhiteSpace(id)).Distinct(StringComparer.Ordinal).ToList();
        if (distinctIds.Count == 0) return (0, null);

        long now = NowMs(nowMs);
        var cancelledIds = new List<string>();
        List<UndoToken> tokens = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            Dictionary<string, Occurrence> nextMap = await LoadNextActiveOccurrenceByTaskIdsAsync(conn, distinctIds, cancellationToken).ConfigureAwait(false);
            var list = new List<UndoToken>();

            foreach (string taskId in distinctIds)
            {
                if (!nextMap.TryGetValue(taskId, out Occurrence? occ)) continue;
                TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
                if (task is null || task.Deleted || task.Archived || task.TriggerType is TriggerType.Inbox or TriggerType.Timer) continue;

                Occurrence prevSnapshot = occ.Clone();
                OccurrenceTransitionResult transition = ReminderStateMachine.OnSnooze(occ, task, snoozeUntilMs, now);
                if (transition.LogAction is null) continue;

                Occurrence updated = transition.Updated;
                updated.Hlc = _hlc.Tick(now);
                updated.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await UpdateOccurrenceRowAsync(conn, tx, updated, cancellationToken).ConfigureAwait(false);

                string payload = JsonSerializer.Serialize(
                    new ActionLogPayload(SnoozeMinutes: snoozeMinutes, SnoozeUntilMs: snoozeUntilMs),
                    DomainJsonContext.Default.ActionLogPayload);
                await InsertActionLogInTxAsync(conn, tx, updated.Id, task.Id, ActionLogType.Snooze, now, payload, cancellationToken).ConfigureAwait(false);

                cancelledIds.Add(updated.Id);
                list.Add(new OccurrenceUndoToken(prevSnapshot, "snooze"));
            }

            return list;
        }, cancellationToken).ConfigureAwait(false);

        if (tokens.Count > 0)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: cancelledIds));
        }

        return (tokens.Count, tokens.Count > 0 ? new BatchUndoToken(tokens) : null);
    }

    public async Task<(int ChangedCount, BatchTagAssignUndoToken? UndoToken)> BatchAssignTagWithUndoAsync(
        IReadOnlyList<string> taskIds,
        string tagId,
        bool add,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        IReadOnlyList<string> changed = await BatchAssignTagAsync(taskIds, tagId, add, nowMs, cancellationToken).ConfigureAwait(false);
        return (changed.Count, changed.Count > 0 ? new BatchTagAssignUndoToken(changed, tagId, WasAdded: add) : null);
    }

    public async Task<(int ChangedCount, BatchUndoToken? UndoToken)> BatchSetArchivedWithUndoAsync(
        IReadOnlyList<string> taskIds,
        bool archived,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        IReadOnlyList<(string TaskId, bool PrevArchived)> changed = await BatchSetArchivedAsync(taskIds, archived, nowMs, cancellationToken).ConfigureAwait(false);
        if (changed.Count == 0) return (0, null);
        List<UndoToken> tokens = changed.Select(c => (UndoToken)new TaskArchiveUndoToken(c.TaskId, c.PrevArchived)).ToList();
        return (changed.Count, new BatchUndoToken(tokens));
    }

    public async Task<(int DeletedCount, BatchUndoToken? UndoToken)> BatchSoftDeleteTasksWithUndoAsync(
        IReadOnlyList<string> taskIds,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        List<string> distinctIds = taskIds.Where(id => !string.IsNullOrWhiteSpace(id)).Distinct(StringComparer.Ordinal).ToList();
        if (distinctIds.Count == 0) return (0, null);

        long now = NowMs(nowMs);
        var cancelledOccIds = new List<string>();
        List<UndoToken> tokens = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            Dictionary<string, List<TagItem>> tagsMap = await LoadTagsByTaskIdsAsync(conn, distinctIds, cancellationToken).ConfigureAwait(false);
            var list = new List<UndoToken>();

            foreach (string taskId in distinctIds)
            {
                TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
                if (task is null || task.Deleted) continue;

                List<Occurrence> activeOccs = await GetNonDeletedOccurrencesForTaskInTxAsync(conn, tx, taskId, cancellationToken).ConfigureAwait(false);
                List<string> tagIds = tagsMap.TryGetValue(taskId, out List<TagItem>? tList)
                    ? tList.Select(t => t.Id).ToList()
                    : [];

                task.Deleted = true;
                task.UpdatedAtMs = now;
                task.Hlc = _hlc.Tick(now);
                task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await UpdateTaskRowAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);

                foreach (Occurrence occ in activeOccs)
                {
                    await SoftDeleteOccurrenceInTxAsync(conn, tx, occ.Id, now, cancellationToken).ConfigureAwait(false);
                    cancelledOccIds.Add(occ.Id);
                }

                await ReconcileTaskTagsInTxAsync(conn, tx, taskId, [], now, cancellationToken).ConfigureAwait(false);

                list.Add(new TaskDeleteUndoToken(
                    TaskId: taskId,
                    PreviousOccurrenceIds: activeOccs.Select(o => o.Id).ToArray(),
                    PreviousTagIds: tagIds,
                    PreviousOccurrences: activeOccs.Select(o => o.Clone()).ToArray()));
            }

            return list;
        }, cancellationToken).ConfigureAwait(false);

        if (tokens.Count > 0)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: cancelledOccIds));
        }

        return (tokens.Count, tokens.Count > 0 ? new BatchUndoToken(tokens) : null);
    }

    // =========================================================================
    // E-02b: Atomic Snapshot Restore (TodoRepository.UndoAsync)
    // =========================================================================

    /// <summary>
    /// Atomically restores any previous state captured by an <see cref="UndoToken"/> inside a single
    /// SQLite transaction, cleaning up side-effect occurrences (e.g., INTERVAL next occurrence), reviving
    /// auto-deleted ad-hoc timer tasks, stamping fresh HLC/local_seq, and appending canonical <c>reopen</c>
    /// action logs with <c>{"undo":true,"from":"..."}</c> payload (<c>spec/data-model.md</c> §4).
    /// </summary>
    public async Task<bool> UndoAsync(
        UndoToken token,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(token);
        long now = NowMs(nowMs);
        var cancelledIds = new List<string>();

        bool restored = await _database.ExecuteWriteAsync(
            (conn, tx) => UndoInTxAsync(conn, tx, token, now, cancelledIds, cancellationToken),
            cancellationToken).ConfigureAwait(false);

        if (restored)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: cancelledIds));
        }

        return restored;
    }

    private async Task<bool> UndoInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        UndoToken token,
        long now,
        List<string> cancelledIds,
        CancellationToken ct)
    {
        switch (token)
        {
            case BatchUndoToken batch:
            {
                bool anyRestored = false;
                for (int i = batch.Tokens.Count - 1; i >= 0; i--)
                {
                    if (await UndoInTxAsync(conn, tx, batch.Tokens[i], now, cancelledIds, ct).ConfigureAwait(false))
                    {
                        anyRestored = true;
                    }
                }

                return anyRestored;
            }

            case TaskCreateUndoToken createUndo:
            {
                TaskItem? existing = await GetTaskByIdInTxAsync(conn, tx, createUndo.TaskId, includeDeleted: false, ct).ConfigureAwait(false);
                if (existing is null || existing.Deleted)
                {
                    return false;
                }

                existing.Deleted = true;
                existing.UpdatedAtMs = now;
                existing.Hlc = _hlc.Tick(now);
                existing.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
                await UpdateTaskRowAsync(conn, tx, existing, ct).ConfigureAwait(false);

                List<string> occIds = await GetActiveOccurrenceIdsForTaskInTxAsync(conn, tx, createUndo.TaskId, ct).ConfigureAwait(false);
                foreach (string occId in occIds)
                {
                    await SoftDeleteOccurrenceInTxAsync(conn, tx, occId, now, ct).ConfigureAwait(false);
                    cancelledIds.Add(occId);
                }

                await ReconcileTaskTagsInTxAsync(conn, tx, createUndo.TaskId, [], now, ct).ConfigureAwait(false);
                return true;
            }

            case TaskArchiveUndoToken archiveUndo:
            {
                TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, archiveUndo.TaskId, includeDeleted: false, ct).ConfigureAwait(false);
                if (task is null)
                {
                    return false;
                }

                task.Archived = archiveUndo.PreviousArchived;
                task.UpdatedAtMs = now;
                task.Hlc = _hlc.Tick(now);
                task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
                await UpdateTaskRowAsync(conn, tx, task, ct).ConfigureAwait(false);

                if (task.Archived)
                {
                    List<string> cleared = await ClearFutureFiresForTaskInTxAsync(conn, tx, task.Id, now, ct).ConfigureAwait(false);
                    cancelledIds.AddRange(cleared);
                }
                else
                {
                    await RestoreOccurrencesOnUnarchiveInTxAsync(conn, tx, task, now, ct).ConfigureAwait(false);
                    await EnsureInitialOccurrencesInTxAsync(conn, tx, task, now, ct).ConfigureAwait(false);
                }

                return true;
            }

            case InboxScheduleUndoToken inboxUndo:
                return await RestoreTaskAndOccurrencesSnapshotInTxAsync(
                    conn, tx, inboxUndo.TaskId, inboxUndo.PreviousTask, inboxUndo.PreviousOccurrences, now, cancelledIds, ct).ConfigureAwait(false);

            case TaskRescheduleUndoToken rescheduleUndo:
                return await RestoreTaskAndOccurrencesSnapshotInTxAsync(
                    conn, tx, rescheduleUndo.TaskId, rescheduleUndo.PreviousTask, rescheduleUndo.PreviousOccurrences, now, cancelledIds, ct).ConfigureAwait(false);

            case TagDeleteUndoToken tagUndo:
            {
                string hlc = _hlc.Tick(now);
                long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
                await using (var upsertTag = conn.CreateCommand())
                {
                    upsertTag.Transaction = tx;
                    upsertTag.CommandText = """
                        INSERT INTO tags (id, name, color_hex, hlc, deleted, local_seq)
                        VALUES ($id, $name, $color, $hlc, 0, $seq)
                        ON CONFLICT(id) DO UPDATE SET name = excluded.name, color_hex = excluded.color_hex, deleted = 0, hlc = excluded.hlc, local_seq = excluded.local_seq;
                        """;
                    upsertTag.Parameters.AddWithValue("$id", tagUndo.Tag.Id);
                    upsertTag.Parameters.AddWithValue("$name", tagUndo.Tag.Name);
                    upsertTag.Parameters.AddWithValue("$color", tagUndo.Tag.ColorHex);
                    upsertTag.Parameters.AddWithValue("$hlc", hlc);
                    upsertTag.Parameters.AddWithValue("$seq", seq);
                    await upsertTag.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
                }

                foreach (string taskId in tagUndo.LinkedTaskIds.Distinct(StringComparer.Ordinal))
                {
                    string lHlc = _hlc.Tick(now);
                    long lSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
                    await using var linkCmd = conn.CreateCommand();
                    linkCmd.Transaction = tx;
                    linkCmd.CommandText = """
                        INSERT INTO task_tags (task_id, tag_id, hlc, deleted, local_seq)
                        VALUES ($taskId, $tagId, $hlc, 0, $seq)
                        ON CONFLICT(task_id, tag_id) DO UPDATE SET deleted = 0, hlc = excluded.hlc, local_seq = excluded.local_seq;
                        """;
                    linkCmd.Parameters.AddWithValue("$taskId", taskId);
                    linkCmd.Parameters.AddWithValue("$tagId", tagUndo.Tag.Id);
                    linkCmd.Parameters.AddWithValue("$hlc", lHlc);
                    linkCmd.Parameters.AddWithValue("$seq", lSeq);
                    await linkCmd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
                }

                return true;
            }

            case BatchTagAssignUndoToken batchTagUndo:
            {
                bool targetAdd = !batchTagUndo.WasAdded;
                foreach (string taskId in batchTagUndo.TaskIds.Distinct(StringComparer.Ordinal))
                {
                    string hlc = _hlc.Tick(now);
                    long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
                    await using var cmd = conn.CreateCommand();
                    cmd.Transaction = tx;
                    if (targetAdd)
                    {
                        cmd.CommandText = """
                            INSERT INTO task_tags (task_id, tag_id, hlc, deleted, local_seq)
                            VALUES ($taskId, $tagId, $hlc, 0, $seq)
                            ON CONFLICT(task_id, tag_id) DO UPDATE SET deleted = 0, hlc = excluded.hlc, local_seq = excluded.local_seq;
                            """;
                    }
                    else
                    {
                        cmd.CommandText = "UPDATE task_tags SET deleted = 1, hlc = $hlc, local_seq = $seq WHERE task_id = $taskId AND tag_id = $tagId;";
                    }

                    cmd.Parameters.AddWithValue("$taskId", taskId);
                    cmd.Parameters.AddWithValue("$tagId", batchTagUndo.TagId);
                    cmd.Parameters.AddWithValue("$hlc", hlc);
                    cmd.Parameters.AddWithValue("$seq", seq);
                    await cmd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
                }

                return batchTagUndo.TaskIds.Count > 0;
            }

            case TaskDeleteUndoToken deleteUndo:
            {
                TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, deleteUndo.TaskId, includeDeleted: true, ct).ConfigureAwait(false);
                if (task is null)
                {
                    return false;
                }

                task.Deleted = false;
                task.UpdatedAtMs = now;
                task.Hlc = _hlc.Tick(now);
                task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
                await UpsertTaskVerbatimInTxAsync(conn, tx, task, ct).ConfigureAwait(false);

                Dictionary<string, Occurrence>? snapMap = deleteUndo.PreviousOccurrences?
                    .ToDictionary(o => o.Id, StringComparer.Ordinal);

                foreach (string occId in deleteUndo.PreviousOccurrenceIds)
                {
                    Occurrence? existing = await GetOccurrenceByIdInTxAsync(conn, tx, occId, ct).ConfigureAwait(false);
                    if (existing is null) continue;

                    Occurrence restored = snapMap is not null && snapMap.TryGetValue(occId, out Occurrence? snap)
                        ? snap.Clone()
                        : existing.Clone();

                    restored.Deleted = false;
                    restored.UpdatedAtMs = now;
                    restored.NextFireAtMs = ComputeRestoredNextFireAtMs(restored, task, now);
                    restored.Hlc = _hlc.Tick(now);
                    restored.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
                    await UpsertOccurrenceVerbatimInTxAsync(conn, tx, restored, ct).ConfigureAwait(false);
                }

                if (deleteUndo.PreviousTagIds.Count > 0)
                {
                    await ReconcileTaskTagsInTxAsync(conn, tx, deleteUndo.TaskId, deleteUndo.PreviousTagIds, now, ct).ConfigureAwait(false);
                }

                return true;
            }

            case OccurrenceUndoToken occUndo:
            {
                Occurrence prev = occUndo.Previous;

                // 1. Revive auto-deleted ad-hoc timer task if applicable (F-23 / E-02b).
                if (!string.IsNullOrWhiteSpace(occUndo.AutoDeletedAdhocTaskId))
                {
                    TaskItem? adhocTask = await GetTaskByIdInTxAsync(conn, tx, occUndo.AutoDeletedAdhocTaskId, includeDeleted: true, ct).ConfigureAwait(false);
                    if (adhocTask is not null && adhocTask.Deleted)
                    {
                        adhocTask.Deleted = false;
                        adhocTask.UpdatedAtMs = now;
                        adhocTask.Hlc = _hlc.Tick(now);
                        adhocTask.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
                        await UpsertTaskVerbatimInTxAsync(conn, tx, adhocTask, ct).ConfigureAwait(false);
                    }
                }

                TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, prev.TaskId, includeDeleted: true, ct).ConfigureAwait(false);
                if (task is null)
                {
                    return false;
                }

                // 2. Soft-delete side-effect INTERVAL next occurrence created during MarkDone/MarkSkipped (E-02b / U-02).
                if (!string.IsNullOrWhiteSpace(occUndo.CreatedIntervalOccurrenceId))
                {
                    Occurrence? side = await GetOccurrenceByIdInTxAsync(conn, tx, occUndo.CreatedIntervalOccurrenceId, ct).ConfigureAwait(false);
                    if (side is not null && !side.Deleted)
                    {
                        await SoftDeleteOccurrenceInTxAsync(conn, tx, side.Id, now, ct).ConfigureAwait(false);
                        cancelledIds.Add(side.Id);
                    }
                }

                // 3. Restore exact occurrence snapshot with safe NextFireAtMs adjustment.
                Occurrence restoredOcc = prev.Clone();
                restoredOcc.Deleted = false;
                restoredOcc.NextFireAtMs = ComputeRestoredNextFireAtMs(prev, task, now);
                restoredOcc.UpdatedAtMs = now;
                restoredOcc.Hlc = _hlc.Tick(now);
                restoredOcc.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
                await UpsertOccurrenceVerbatimInTxAsync(conn, tx, restoredOcc, ct).ConfigureAwait(false);

                // 4. Append canonical reopen log with {"undo":true,"from":"<fromAction>"} payload (spec/data-model.md §4 / N-61).
                string payload = JsonSerializer.Serialize(
                    new ActionLogPayload(Undo: true, From: occUndo.FromAction),
                    DomainJsonContext.Default.ActionLogPayload);
                await InsertActionLogInTxAsync(conn, tx, restoredOcc.Id, task.Id, ActionLogType.Reopen, now, payload, ct).ConfigureAwait(false);

                return true;
            }

            default:
                return false;
        }
    }

    private async Task<bool> RestoreTaskAndOccurrencesSnapshotInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string taskId,
        TaskItem prevTaskSnapshot,
        IReadOnlyList<Occurrence> prevOccurrences,
        long now,
        List<string> cancelledIds,
        CancellationToken ct)
    {
        TaskItem restoredTask = prevTaskSnapshot.Clone();
        restoredTask.UpdatedAtMs = now;
        restoredTask.Hlc = _hlc.Tick(now);
        restoredTask.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
        await UpsertTaskVerbatimInTxAsync(conn, tx, restoredTask, ct).ConfigureAwait(false);

        List<Occurrence> currentOccs = await GetNonDeletedOccurrencesForTaskInTxAsync(conn, tx, taskId, ct).ConfigureAwait(false);
        var prevIds = new HashSet<string>(prevOccurrences.Select(o => o.Id), StringComparer.Ordinal);

        foreach (Occurrence cur in currentOccs)
        {
            if (!prevIds.Contains(cur.Id))
            {
                await SoftDeleteOccurrenceInTxAsync(conn, tx, cur.Id, now, ct).ConfigureAwait(false);
                cancelledIds.Add(cur.Id);
            }
        }

        foreach (Occurrence prevOcc in prevOccurrences)
        {
            Occurrence restored = prevOcc.Clone();
            restored.Deleted = false;
            restored.NextFireAtMs = ComputeRestoredNextFireAtMs(prevOcc, restoredTask, now);
            restored.UpdatedAtMs = now;
            restored.Hlc = _hlc.Tick(now);
            restored.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, ct).ConfigureAwait(false);
            await UpsertOccurrenceVerbatimInTxAsync(conn, tx, restored, ct).ConfigureAwait(false);
        }

        return true;
    }

    /// <summary>
    /// Matches Android <c>TodoRepository.restore</c>: when restoring a FIRED confirm/alarm occurrence
    /// whose <c>NextFireAtMs</c> has already elapsed, push it forward by one nag interval so it doesn't
    /// immediately spam while still preserving nagging.
    /// </summary>
    private static long? ComputeRestoredNextFireAtMs(Occurrence prev, TaskItem task, long now)
    {
        if (!prev.NextFireAtMs.HasValue)
        {
            if (prev.State == OccurrenceState.Pending && prev.ScheduledAtMs.HasValue && prev.ScheduledAtMs.Value > now)
            {
                return ReminderStateMachine.ComputeInitialNextFireAt(task, prev.ScheduledAtMs.Value, now, prev.GetFiredLeadIndices());
            }

            return null;
        }

        if (prev.NextFireAtMs.Value <= now &&
            prev.State == OccurrenceState.Fired &&
            task.AckMode != AckMode.Notify)
        {
            NagPolicy policy = task.GetNagPolicy();
            return now + Math.Max(1, policy.IntervalMinutes) * 60_000L;
        }

        return prev.NextFireAtMs.Value;
    }

    private static async Task<List<Occurrence>> GetNonDeletedOccurrencesForTaskInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string taskId,
        CancellationToken ct)
    {
        var list = new List<Occurrence>();
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = "SELECT * FROM occurrences WHERE task_id = $taskId AND deleted = 0;";
        cmd.Parameters.AddWithValue("$taskId", taskId);
        await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
        while (await reader.ReadAsync(ct).ConfigureAwait(false))
        {
            list.Add(ReadOccurrence(reader));
        }

        return list;
    }

    private static async Task<List<string>> GetActiveTagIdsForTaskInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string taskId,
        CancellationToken ct)
    {
        var list = new List<string>();
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = "SELECT tag_id FROM task_tags WHERE task_id = $taskId AND deleted = 0;";
        cmd.Parameters.AddWithValue("$taskId", taskId);
        await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
        while (await reader.ReadAsync(ct).ConfigureAwait(false))
        {
            list.Add(reader.GetString(0));
        }

        return list;
    }
}
