using System.Text.Json;
using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Undo;
using Xunit;

namespace TodoAssistant.Tests;

/// <summary>
/// E-02b / I-09b / N-61: Comprehensive tests for snapshot-based <see cref="UndoToken"/> restoration
/// matching Android's <c>TodoRepository.restore(token)</c> and <c>spec/data-model.md</c> §4.
/// </summary>
public sealed class UndoTokenTests : IDisposable
{
    private readonly string _tempDir;
    private readonly TodoRepository _repo;
    private readonly AppDatabase _db;

    public UndoTokenTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"todoassist-undo-{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
        _db = new AppDatabase(Path.Combine(_tempDir, "undo-test.db"));
        var uuid = new UuidV7Generator();
        var hlc = new HlcClock(uuid.NextString());
        _repo = new TodoRepository(_db, hlc, uuid);
    }

    public void Dispose()
    {
        SqliteConnection.ClearAllPools();
        try { Directory.Delete(_tempDir, recursive: true); } catch { }
    }

    [Fact]
    public async Task UndoMarkDone_IntervalTask_RestoresSnapshotSoftDeletesSpawnedNextAndLogsReopenPayload()
    {
        await _repo.InitializeAsync();
        long t0 = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T09:00:00+08:00");
        long t1 = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T10:00:00+08:00");
        long t2 = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T10:00:05+08:00");

        TaskItem task = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "换床单",
            TriggerType = TriggerType.Interval,
            IntervalDays = 7,
            DueAtMs = t0,
            TimeOfDayMinutes = 540,
            Timezone = "Asia/Shanghai",
            AckMode = AckMode.Confirm
        }, nowMs: t0);

        IReadOnlyList<Occurrence> initialOccs = await _repo.GetOccurrencesForTaskAsync(task.Id);
        Occurrence first = Assert.Single(initialOccs);

        // Simulate fired state with nagCount = 2 before completing
        FireTransitionResult? fire1 = await _repo.ProcessFireAsync(first.Id, t0);
        Assert.NotNull(fire1);
        FireTransitionResult? fire2 = await _repo.ProcessFireAsync(first.Id, t0 + 10 * 60_000L);
        Assert.NotNull(fire2);

        OccurrenceActionResult doneRes = await _repo.MarkDoneAsync(first.Id, nowMs: t1);
        Assert.NotNull(doneRes.NextIntervalOccurrence);
        Assert.IsType<OccurrenceUndoToken>(doneRes.UndoToken);
        string spawnedNextId = doneRes.NextIntervalOccurrence!.Id;

        // Verify spawned interval occurrence exists before undo
        Assert.Equal(2, (await _repo.GetOccurrencesForTaskAsync(task.Id)).Count);

        bool restored = await _repo.UndoAsync(doneRes.UndoToken!, nowMs: t2);
        Assert.True(restored);

        // Spawned next interval occurrence MUST be soft-deleted
        IReadOnlyList<Occurrence> afterUndoOccs = await _repo.GetOccurrencesForTaskAsync(task.Id);
        Occurrence restoredOcc = Assert.Single(afterUndoOccs);
        Assert.Equal(first.Id, restoredOcc.Id);
        Assert.DoesNotContain(afterUndoOccs, o => o.Id == spawnedNextId);

        // Exact snapshot restored: state = Fired, nagCount = 2, NextFireAtMs pushed forward by 1 nag interval (10m)
        Assert.Equal(OccurrenceState.Fired, restoredOcc.State);
        Assert.Equal(2, restoredOcc.NagCount);
        Assert.Equal(t2 + 10 * 60_000L, restoredOcc.NextFireAtMs);

        // Canonical reopen log payload: {"undo":true,"from":"done"}
        IReadOnlyList<ActionLog> logs = await _repo.GetActionLogsForOccurrenceAsync(first.Id);
        ActionLog reopenLog = Assert.Single(logs, l => l.Action == ActionLogType.Reopen);
        Assert.NotNull(reopenLog.PayloadJson);
        using JsonDocument doc = JsonDocument.Parse(reopenLog.PayloadJson!);
        Assert.True(doc.RootElement.GetProperty("undo").GetBoolean());
        Assert.Equal("done", doc.RootElement.GetProperty("from").GetString());
    }

    [Fact]
    public async Task UndoMarkDone_AdhocTimer_RevivesAutoDeletedAdhocTaskAndTimerOccurrence()
    {
        await _repo.InitializeAsync();
        long t0 = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T14:00:00+08:00");
        long t1 = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T14:05:00+08:00");
        long t2 = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T14:05:03+08:00");

        var (adhocTask, timerOcc) = await _repo.StartAdhocTimerAsync(
            minutes: 15,
            title: "泡面",
            ackMode: AckMode.Confirm,
            nowMs: t0);

        OccurrenceActionResult doneRes = await _repo.MarkDoneAsync(timerOcc.Id, nowMs: t1);
        OccurrenceUndoToken token = Assert.IsType<OccurrenceUndoToken>(doneRes.UndoToken);
        Assert.Equal(adhocTask.Id, token.AutoDeletedAdhocTaskId);

        // Task was auto-deleted upon completion
        Assert.Null(await _repo.GetTaskByIdAsync(adhocTask.Id, includeDeleted: false));

        bool undone = await _repo.UndoAsync(token, nowMs: t2);
        Assert.True(undone);

        TaskItem? revivedTask = await _repo.GetTaskByIdAsync(adhocTask.Id, includeDeleted: false);
        Assert.NotNull(revivedTask);
        Assert.False(revivedTask!.Deleted);

        IReadOnlyList<OccurrenceWithTask> activeTimers = await _repo.GetActiveTimersAsync();
        Assert.Contains(activeTimers, a => a.Occurrence.Id == timerOcc.Id && a.Occurrence.State == OccurrenceState.Pending);
    }

    [Fact]
    public async Task UndoSnooze_RestoresExactPreSnoozeSnapshotAndLogsReopen()
    {
        await _repo.InitializeAsync();
        long t0 = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T15:00:00+08:00");
        long t1 = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T15:01:00+08:00");
        long snoozeTarget = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T16:00:00+08:00");
        long t2 = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T15:01:05+08:00");

        TaskItem task = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "回电话",
            TriggerType = TriggerType.Once,
            DueAtMs = t0,
            Timezone = "Asia/Shanghai",
            AckMode = AckMode.Confirm
        }, nowMs: t0);
        Occurrence occ = Assert.Single(await _repo.GetOccurrencesForTaskAsync(task.Id));
        await _repo.ProcessFireAsync(occ.Id, t0);

        (Occurrence snoozed, OccurrenceUndoToken? undoToken) = await _repo.SnoozeOccurrenceWithUndoAsync(occ.Id, snoozeTarget, nowMs: t1, snoozeMinutes: 60);
        Assert.Equal(OccurrenceState.Snoozed, snoozed.State);
        Assert.NotNull(undoToken);

        Assert.True(await _repo.UndoAsync(undoToken!, nowMs: t2));
        OccurrenceWithTask? restored = await _repo.GetOccurrenceWithTaskAsync(occ.Id);
        Assert.NotNull(restored);
        Assert.Equal(OccurrenceState.Fired, restored!.Occurrence.State);
        Assert.Equal(1, restored.Occurrence.NagCount);
        Assert.Null(restored.Occurrence.SnoozeUntilMs);

        IReadOnlyList<ActionLog> logs = await _repo.GetActionLogsForOccurrenceAsync(occ.Id);
        ActionLog reopenLog = Assert.Single(logs, l => l.Action == ActionLogType.Reopen);
        using JsonDocument doc = JsonDocument.Parse(reopenLog.PayloadJson!);
        Assert.Equal("snooze", doc.RootElement.GetProperty("from").GetString());
    }

    [Fact]
    public async Task UndoTaskDelete_RestoresOnlyActiveOccurrencesNotEarlierTombstones()
    {
        await _repo.InitializeAsync();
        long dueA = TestVectorPaths.ParseIsoToUtcMs("2026-12-02T10:00:00+08:00");
        long dueB = TestVectorPaths.ParseIsoToUtcMs("2026-12-03T10:00:00+08:00");
        long t0 = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T09:00:00+08:00");

        TagItem tag = await _repo.CreateOrGetTagAsync("工作", nowMs: t0);
        TaskItem task = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "提交报告",
            TriggerType = TriggerType.Once,
            DueAtMs = dueA,
            Timezone = "Asia/Shanghai",
            AckMode = AckMode.Confirm
        }, tagIds: [tag.Id], nowMs: t0);

        // Edit A -> B (tombstones occurrence at dueA)
        task.DueAtMs = dueB;
        await _repo.UpdateTaskAsync(task, tagIds: [tag.Id], nowMs: t0 + 10_000);
        Occurrence activeAtB = Assert.Single(await _repo.GetOccurrencesForTaskAsync(task.Id));
        Assert.Equal(dueB, activeAtB.ScheduledAtMs);

        // Delete task -> captures ONLY activeAtB (NOT tombstoned dueA!)
        TaskDeleteUndoToken? deleteToken = await _repo.SoftDeleteTaskWithUndoAsync(task.Id, nowMs: t0 + 20_000);
        Assert.NotNull(deleteToken);
        Assert.Single(deleteToken!.PreviousOccurrenceIds, activeAtB.Id);
        Assert.Single(deleteToken.PreviousTagIds, tag.Id);

        // Undo delete -> ONLY activeAtB is revived; dueA stays tombstoned!
        Assert.True(await _repo.UndoAsync(deleteToken, nowMs: t0 + 30_000));
        Occurrence afterRestore = Assert.Single(await _repo.GetOccurrencesForTaskAsync(task.Id));
        Assert.Equal(activeAtB.Id, afterRestore.Id);
        Assert.Equal(dueB, afterRestore.NextFireAtMs);
        Assert.Single(await _repo.GetTagsForTaskAsync(task.Id), t => t.Id == tag.Id);
    }

    [Fact]
    public async Task UndoInboxSchedule_AndReschedule_AndTagDelete_AndBatch_AllRestoreAtomically()
    {
        await _repo.InitializeAsync();
        long t0 = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T09:00:00+08:00");
        long target1 = TestVectorPaths.ParseIsoToUtcMs("2026-12-02T15:00:00+08:00");
        long target2 = TestVectorPaths.ParseIsoToUtcMs("2026-12-04T18:00:00+08:00");

        // 1. Inbox schedule + undo
        TaskItem inboxTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "买书",
            TriggerType = TriggerType.Inbox,
            Timezone = "Asia/Shanghai"
        }, nowMs: t0);

        (_, InboxScheduleUndoToken? inboxUndo) = await _repo.ScheduleInboxTaskWithUndoAsync(inboxTask.Id, target1, nowMs: t0 + 1000);
        Assert.NotNull(inboxUndo);
        Assert.Equal(TriggerType.Once, (await _repo.GetTaskByIdAsync(inboxTask.Id))!.TriggerType);

        Assert.True(await _repo.UndoAsync(inboxUndo!, nowMs: t0 + 2000));
        TaskItem? revertedInbox = await _repo.GetTaskByIdAsync(inboxTask.Id);
        Assert.Equal(TriggerType.Inbox, revertedInbox!.TriggerType);
        Assert.Null(revertedInbox.DueAtMs);
        Occurrence inboxOcc = Assert.Single(await _repo.GetOccurrencesForTaskAsync(inboxTask.Id));
        Assert.Equal($"{inboxTask.Id}@inbox", inboxOcc.Id);

        // 2. Reschedule Once task with alsoUpdateTaskDueTime + undo
        TaskItem onceTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "看牙",
            TriggerType = TriggerType.Once,
            DueAtMs = target1,
            Timezone = "Asia/Shanghai",
            AckMode = AckMode.Confirm
        }, nowMs: t0 + 3000);
        Occurrence onceOcc = Assert.Single(await _repo.GetOccurrencesForTaskAsync(onceTask.Id));
        UndoToken? reschedUndo = await _repo.RescheduleOccurrenceWithUndoAsync(onceOcc.Id, target2, alsoUpdateTaskDueTime: true, nowMs: t0 + 4000);
        Assert.IsType<TaskRescheduleUndoToken>(reschedUndo);
        Assert.Equal(target2, (await _repo.GetTaskByIdAsync(onceTask.Id))!.DueAtMs);

        Assert.True(await _repo.UndoAsync(reschedUndo!, nowMs: t0 + 5000));
        Assert.Equal(target1, (await _repo.GetTaskByIdAsync(onceTask.Id))!.DueAtMs);
        Assert.Equal(onceOcc.Id, Assert.Single(await _repo.GetOccurrencesForTaskAsync(onceTask.Id)).Id);

        // 3. Tag delete + undo
        TagItem tag = await _repo.CreateOrGetTagAsync("生活", nowMs: t0 + 6000);
        await _repo.SetTaskTagsAsync(onceTask.Id, [tag.Id], nowMs: t0 + 6500);
        TagDeleteUndoToken? tagUndo = await _repo.SoftDeleteTagWithUndoAsync(tag.Id, nowMs: t0 + 7000);
        Assert.NotNull(tagUndo);
        Assert.Empty(await _repo.GetTagsAsync());

        Assert.True(await _repo.UndoAsync(tagUndo!, nowMs: t0 + 8000));
        Assert.Single(await _repo.GetTagsAsync(), t => t.Id == tag.Id);
        Assert.Single(await _repo.GetTagsForTaskAsync(onceTask.Id), t => t.Id == tag.Id);

        // 4. Batch complete + undo in single transaction
        (int completedCount, BatchUndoToken? batchUndo) = await _repo.BatchCompleteTasksWithUndoAsync([inboxTask.Id, onceTask.Id], nowMs: t0 + 9000);
        Assert.Equal(2, completedCount);
        Assert.NotNull(batchUndo);
        Assert.True(await _repo.UndoAsync(batchUndo!, nowMs: t0 + 10_000));
        Assert.Equal(OccurrenceState.Pending, Assert.Single(await _repo.GetOccurrencesForTaskAsync(onceTask.Id)).State);
    }
}
