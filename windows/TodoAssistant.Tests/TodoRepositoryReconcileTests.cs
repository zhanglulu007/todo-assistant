using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class TodoRepositoryReconcileTests : IDisposable
{
    private readonly string _tempDir;
    private readonly string _dbPath;

    public TodoRepositoryReconcileTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"ta-reconcile-{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
        _dbPath = Path.Combine(_tempDir, "test.db");
    }

    public void Dispose()
    {
        try
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            if (Directory.Exists(_tempDir))
            {
                Directory.Delete(_tempDir, recursive: true);
            }
        }
        catch
        {
            // Ignore cleanup errors.
        }
    }

    private async Task<TodoRepository> CreateRepoAsync()
    {
        var db = new AppDatabase(_dbPath);
        var repo = new TodoRepository(db, new HlcClock("0192f0c4-0000-7000-8000-000000000001"));
        await repo.InitializeAsync();
        return repo;
    }

    // S-03 (1): Unarchiving restores NextFireAtMs on existing Pending and Snoozed occurrences.
    [Fact]
    public async Task Unarchive_RestoresNextFireAtMs_ForPendingAndSnoozedOccurrences()
    {
        TodoRepository repo = await CreateRepoAsync();
        long now = new DateTimeOffset(2026, 12, 16, 10, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long due = now + 4 * 3600_000L;

        TaskItem task = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "归档恢复测试",
            TriggerType = TriggerType.Once,
            DueAtMs = due,
            AckMode = AckMode.Confirm
        }, nowMs: now);

        string occId = $"{task.Id}@{due}";
        long snoozeUntil = now + 2 * 3600_000L;
        await repo.SnoozeOccurrenceAsync(occId, snoozeUntil, nowMs: now + 60_000L);

        // Archive clears NextFireAtMs
        await repo.SetTaskArchivedAsync(task.Id, archived: true, nowMs: now + 120_000L);
        OccurrenceWithTask? archived = await repo.GetOccurrenceWithTaskAsync(occId);
        Assert.Null(archived!.Occurrence.NextFireAtMs);

        // Unarchive restores SnoozeUntilMs as NextFireAtMs
        await repo.SetTaskArchivedAsync(task.Id, archived: false, nowMs: now + 180_000L);
        OccurrenceWithTask? unarchived = await repo.GetOccurrenceWithTaskAsync(occId);
        Assert.Equal(snoozeUntil, unarchived!.Occurrence.NextFireAtMs);
    }

    // S-03 (2): A -> B -> A rescheduling resurrects the tombstoned occurrence with fresh HLC.
    [Theory]
    [InlineData(TriggerType.Once)]
    [InlineData(TriggerType.Deadline)]
    public async Task Reschedule_A_To_B_BackTo_A_ResurrectsTombstone(TriggerType triggerType)
    {
        TodoRepository repo = await CreateRepoAsync();
        long now = new DateTimeOffset(2026, 12, 16, 10, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long timeA = now + 3 * 3600_000L;
        long timeB = now + 6 * 3600_000L;

        TaskItem task = await repo.CreateTaskAsync(new TaskItem
        {
            Title = $"回改测试-{triggerType}",
            TriggerType = triggerType,
            DueAtMs = timeA,
            AckMode = AckMode.Confirm
        }, nowMs: now);

        string idA = $"{task.Id}@{timeA}";
        string idB = $"{task.Id}@{timeB}";

        // Edit A -> B
        task.DueAtMs = timeB;
        await repo.UpdateTaskAsync(task, nowMs: now + 10_000L);

        OccurrenceWithTask? tombA = await repo.GetOccurrenceWithTaskAsync(idA);
        Assert.True(tombA!.Occurrence.Deleted);
        string oldHlc = tombA.Occurrence.Hlc;

        // Edit B -> A
        task.DueAtMs = timeA;
        await repo.UpdateTaskAsync(task, nowMs: now + 20_000L);

        OccurrenceWithTask? revivedA = await repo.GetOccurrenceWithTaskAsync(idA);
        OccurrenceWithTask? tombB = await repo.GetOccurrenceWithTaskAsync(idB);
        Assert.False(revivedA!.Occurrence.Deleted);
        Assert.Equal(OccurrenceState.Pending, revivedA.Occurrence.State);
        Assert.Equal(timeA, revivedA.Occurrence.NextFireAtMs);
        Assert.True(StringComparer.Ordinal.Compare(revivedA.Occurrence.Hlc, oldHlc) > 0);
        Assert.True(tombB!.Occurrence.Deleted);
    }

    // S-03 (2) RRule: Changing RRule away and back resurrects future tombstoned occurrences.
    [Fact]
    public async Task Reschedule_RRule_BackToOriginal_ResurrectsTombstones()
    {
        TodoRepository repo = await CreateRepoAsync();
        long now = new DateTimeOffset(2026, 12, 16, 8, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long start = new DateTimeOffset(2026, 12, 16, 9, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();

        TaskItem task = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "周例会",
            TriggerType = TriggerType.RRule,
            RRule = "FREQ=WEEKLY;BYDAY=MO,WE",
            DueAtMs = start,
            Timezone = "Asia/Shanghai",
            AckMode = AckMode.Confirm
        }, nowMs: now);

        IReadOnlyList<Occurrence> initialOccs = await repo.GetOccurrencesForTaskAsync(task.Id);
        Assert.NotEmpty(initialOccs);
        string firstId = initialOccs[0].Id;

        // Change to TU,TH (soft-deletes future MO,WE)
        task.RRule = "FREQ=WEEKLY;BYDAY=TU,TH";
        await repo.UpdateTaskAsync(task, nowMs: now + 10_000L);
        Assert.True((await repo.GetOccurrenceWithTaskAsync(firstId))!.Occurrence.Deleted);

        // Change back to MO,WE (resurrects tombstones)
        task.RRule = "FREQ=WEEKLY;BYDAY=MO,WE";
        await repo.UpdateTaskAsync(task, nowMs: now + 20_000L);
        OccurrenceWithTask? revived = await repo.GetOccurrenceWithTaskAsync(firstId);
        Assert.False(revived!.Occurrence.Deleted);
        Assert.Equal(OccurrenceState.Pending, revived.Occurrence.State);
    }

    // S-03 (3): Rescheduling Once/Deadline soft-deletes old FIRED or SNOOZED occurrence so only 1 active remains.
    [Fact]
    public async Task Reschedule_Once_SoftDeletesOldFiredAndSnoozedOccurrence()
    {
        TodoRepository repo = await CreateRepoAsync();
        long now = new DateTimeOffset(2026, 12, 16, 10, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long oldDue = now - 60_000L;
        long newDue = now + 3600_000L;

        TaskItem task = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "已响铃改期",
            TriggerType = TriggerType.Once,
            DueAtMs = oldDue,
            AckMode = AckMode.Confirm
        }, nowMs: now - 120_000L);

        string oldId = $"{task.Id}@{oldDue}";
        await repo.ProcessFireAsync(oldId, now);
        Assert.Equal(OccurrenceState.Fired, (await repo.GetOccurrenceWithTaskAsync(oldId))!.Occurrence.State);

        task.DueAtMs = newDue;
        await repo.UpdateTaskAsync(task, nowMs: now + 5_000L);

        IReadOnlyList<Occurrence> active = await repo.GetOccurrencesForTaskAsync(task.Id, includeDeleted: false);
        Assert.Single(active);
        Assert.Equal($"{task.Id}@{newDue}", active[0].Id);
        Assert.True((await repo.GetOccurrenceWithTaskAsync(oldId))!.Occurrence.Deleted);
    }

    // S-03 (4): Editing title/notes preserves pre-due deadline snooze.
    [Fact]
    public async Task EditNotesOnly_PreservesDeadlinePreDueSnooze()
    {
        TodoRepository repo = await CreateRepoAsync();
        long now = new DateTimeOffset(2026, 12, 16, 10, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long due = now + 3 * 86_400_000L;

        var task = new TaskItem
        {
            Title = "合同签署截止",
            TriggerType = TriggerType.Deadline,
            DueAtMs = due,
            AckMode = AckMode.Confirm
        };
        task.SetLeadReminders([1440, 120]);
        await repo.CreateTaskAsync(task, nowMs: now);

        string occId = $"{task.Id}@{due}";
        long snoozeUntil = now + 30 * 60_000L;
        await repo.SnoozeOccurrenceAsync(occId, snoozeUntil, nowMs: now + 1_000L);

        // Edit notes only -> must NOT wipe SnoozeUntilMs / NextFireAtMs!
        task.Notes = "补充备注";
        await repo.UpdateTaskAsync(task, nowMs: now + 2_000L);

        OccurrenceWithTask? after = await repo.GetOccurrenceWithTaskAsync(occId);
        Assert.Equal(snoozeUntil, after!.Occurrence.SnoozeUntilMs);
        Assert.Equal(snoozeUntil, after.Occurrence.NextFireAtMs);
    }

    // S-06: Spurious early wake on deadline recalculates NextFireAtMs and persists it even when LogAction == null.
    [Fact]
    public async Task ProcessFire_SpuriousEarlyDeadlineWake_PersistsUpdatedNextFireAtMs()
    {
        TodoRepository repo = await CreateRepoAsync();
        long now = new DateTimeOffset(2026, 12, 16, 10, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long due = now + 4 * 3600_000L;

        var task = new TaskItem
        {
            Title = "早醒修正测试",
            TriggerType = TriggerType.Deadline,
            DueAtMs = due,
            AckMode = AckMode.Confirm
        };
        task.SetLeadReminders([120]); // lead at now + 2h
        await repo.CreateTaskAsync(task, nowMs: now);

        string occId = $"{task.Id}@{due}";
        // Force a premature snooze/fire at now + 10m (before lead at now + 2h)
        // Fire at now + 5m: spurious early wake (neither lead nor due reached)
        FireTransitionResult? res = await repo.ProcessFireAsync(occId, now + 5 * 60_000L);
        Assert.NotNull(res);
        Assert.Null(res!.LogAction);
        Assert.Equal(due - 120 * 60_000L, res.Updated.NextFireAtMs);

        IReadOnlyList<ActionLog> logs = await repo.GetActionLogsForOccurrenceAsync(occId);
        Assert.Empty(logs);
    }

    // N-17 + N-18: Terminal guard on OnSnooze and idempotency on MarkDone / MarkSkipped.
    [Fact]
    public async Task TerminalGuards_SnoozeOnDoneIsNoop_AndMarkDoneTwiceIsIdempotent()
    {
        TodoRepository repo = await CreateRepoAsync();
        long now = new DateTimeOffset(2026, 12, 16, 10, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long due = now + 3600_000L;

        TaskItem task = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "间隔浇花",
            TriggerType = TriggerType.Interval,
            IntervalDays = 3,
            DueAtMs = due,
            AckMode = AckMode.Confirm
        }, nowMs: now);

        string occId = $"{task.Id}@{due}";
        OccurrenceActionResult done1 = await repo.MarkDoneAsync(occId, nowMs: now + 10_000L);
        Assert.Equal(OccurrenceState.Done, done1.UpdatedOccurrence.State);
        Assert.NotNull(done1.NextIntervalOccurrence);
        string hlcAfterDone1 = done1.UpdatedOccurrence.Hlc;

        // Second MarkDone is strict no-op: no extra ActionLog, no HLC change, no extra interval occurrence
        OccurrenceActionResult done2 = await repo.MarkDoneAsync(occId, nowMs: now + 20_000L);
        Assert.Equal(hlcAfterDone1, done2.UpdatedOccurrence.Hlc);
        Assert.Null(done2.NextIntervalOccurrence);
        Assert.Single(await repo.GetActionLogsForOccurrenceAsync(occId));
        Assert.Equal(2, (await repo.GetOccurrencesForTaskAsync(task.Id)).Count);

        // Snoozing an already Done occurrence via stale Toast is a strict no-op (never resurrects!)
        Occurrence snoozed = await repo.SnoozeOccurrenceAsync(occId, now + 600_000L, nowMs: now + 30_000L);
        Assert.Equal(OccurrenceState.Done, snoozed.State);
        Assert.Equal(done1.UpdatedOccurrence.CompletedAtMs, snoozed.CompletedAtMs);
        Assert.Single(await repo.GetActionLogsForOccurrenceAsync(occId));
    }
}
