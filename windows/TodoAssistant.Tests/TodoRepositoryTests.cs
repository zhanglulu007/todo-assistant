using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class TodoRepositoryTests : IDisposable
{
    private readonly string _tempDir;
    private readonly AppDatabase _db;
    private readonly HlcClock _hlc;
    private readonly TodoRepository _repo;

    private const string DeviceId = "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192";

    public TodoRepositoryTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"TodoAssistantRepoTests_{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
        _db = new AppDatabase(Path.Combine(_tempDir, "todoassistant.db"));
        _hlc = new HlcClock(DeviceId);
        _repo = new TodoRepository(_db, _hlc, new UuidV7Generator(), HolidayCalendar.Default);
    }

    [Fact]
    public async Task AllEightTriggerTypes_CrudAndSchemaCreation_WorkEndToEnd()
    {
        await _repo.InitializeAsync();
        IReadOnlyList<string> tables = await _db.GetTableNamesAsync();
        Assert.Contains("meta", tables);
        Assert.Contains("tasks", tables);
        Assert.Contains("occurrences", tables);
        Assert.Contains("action_logs", tables);
        Assert.Contains("tags", tables);
        Assert.Contains("task_tags", tables);
        Assert.Contains("spike_event_log", tables);

        long now = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T08:00:00+08:00");

        // 1. once
        TaskItem onceTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "提交周报",
            TriggerType = TriggerType.Once,
            DueAtMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T18:00:00+08:00"),
            Timezone = "Asia/Shanghai",
            AckMode = AckMode.Confirm
        }, nowMs: now);

        // 2. rrule
        TaskItem rruleTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "健身打卡",
            TriggerType = TriggerType.RRule,
            DueAtMs = TestVectorPaths.ParseIsoToUtcMs("2026-11-30T20:00:00+08:00"),
            RRule = "FREQ=WEEKLY;BYDAY=MO,WE,FR",
            Timezone = "Asia/Shanghai"
        }, nowMs: now);

        // 3. interval
        TaskItem intervalTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "更换净水器滤芯",
            TriggerType = TriggerType.Interval,
            IntervalDays = 7,
            TimeOfDayMinutes = 600,
            DueAtMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T10:00:00+08:00"),
            Timezone = "Asia/Shanghai"
        }, nowMs: now);

        // 4. timer
        TaskItem timerTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "洗衣服",
            TriggerType = TriggerType.Timer,
            TimerMinutes = 45,
            AckMode = AckMode.Confirm,
            Timezone = "Asia/Shanghai"
        }, nowMs: now);

        // 5. deadline
        TaskItem deadlineTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "缴纳社保",
            TriggerType = TriggerType.Deadline,
            DueAtMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-10T18:00:00+08:00"),
            Timezone = "Asia/Shanghai",
            AckMode = AckMode.Alarm
        }.ApplyLeads([4320, 1440, 120]), nowMs: now);

        // 6. lunar
        TaskItem lunarTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "妈妈农历生日",
            TriggerType = TriggerType.Lunar,
            LunarMonth = 11,
            LunarDay = 15,
            LunarIsLeap = false,
            TimeOfDayMinutes = 540,
            Timezone = "Asia/Shanghai"
        }, nowMs: now);

        // 7. workday
        TaskItem workdayTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "每日站会",
            TriggerType = TriggerType.Workday,
            TimeOfDayMinutes = 570,
            Timezone = "Asia/Shanghai"
        }, nowMs: now);

        // 8. inbox
        TaskItem inboxTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "整理书单",
            TriggerType = TriggerType.Inbox,
            Timezone = "Asia/Shanghai"
        }, nowMs: now);

        IReadOnlyList<TaskWithTags> all = await _repo.GetTasksAsync();
        Assert.Equal(8, all.Count);

        // Verify occurrences created properly
        Assert.Single(await _repo.GetOccurrencesForTaskAsync(onceTask.Id));
        Assert.True((await _repo.GetOccurrencesForTaskAsync(rruleTask.Id)).Count > 10);
        Assert.Single(await _repo.GetOccurrencesForTaskAsync(intervalTask.Id));
        Assert.Empty(await _repo.GetOccurrencesForTaskAsync(timerTask.Id)); // timer does not auto-expand
        Assert.Single(await _repo.GetOccurrencesForTaskAsync(deadlineTask.Id));
        Assert.Single(await _repo.GetOccurrencesForTaskAsync(lunarTask.Id));
        Assert.True((await _repo.GetOccurrencesForTaskAsync(workdayTask.Id)).Count > 30);

        IReadOnlyList<Occurrence> inboxOccs = await _repo.GetOccurrencesForTaskAsync(inboxTask.Id);
        Assert.Single(inboxOccs);
        Assert.Equal($"{inboxTask.Id}@inbox", inboxOccs[0].Id);
        Assert.Null(inboxOccs[0].ScheduledAtMs);
        Assert.Null(inboxOccs[0].NextFireAtMs);
    }

    [Fact]
    public async Task ExpandRecurringWindow_IsIdempotent_AndPreservesDoneAndSnoozed()
    {
        await _repo.InitializeAsync();
        long now = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T08:00:00+08:00");

        TaskItem rruleTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "每日早读",
            TriggerType = TriggerType.RRule,
            DueAtMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T09:00:00+08:00"),
            RRule = "FREQ=DAILY",
            Timezone = "Asia/Shanghai"
        }, nowMs: now);

        IReadOnlyList<Occurrence> occs = await _repo.GetOccurrencesForTaskAsync(rruleTask.Id);
        Assert.True(occs.Count >= 60);

        string firstId = occs[0].Id;
        string secondId = occs[1].Id;
        long snoozeUntil = TestVectorPaths.ParseIsoToUtcMs("2026-12-02T10:00:00+08:00");

        await _repo.MarkDoneAsync(firstId, nowMs: now + 1000);
        await _repo.SnoozeOccurrenceAsync(secondId, snoozeUntil, nowMs: now + 2000, snoozeMinutes: 60);

        // Re-expand over the exact same window: 0 new rows, done & snoozed MUST remain untouched.
        int inserted = await _repo.ExpandRecurringWindowAsync(nowMs: now, pastDays: 2, futureDays: 60);
        Assert.Equal(0, inserted);

        OccurrenceWithTask? firstAfter = await _repo.GetOccurrenceWithTaskAsync(firstId);
        OccurrenceWithTask? secondAfter = await _repo.GetOccurrenceWithTaskAsync(secondId);
        Assert.Equal(OccurrenceState.Done, firstAfter!.Occurrence.State);
        Assert.Null(firstAfter.Occurrence.NextFireAtMs);
        Assert.Equal(OccurrenceState.Snoozed, secondAfter!.Occurrence.State);
        Assert.Equal(snoozeUntil, secondAfter.Occurrence.SnoozeUntilMs);
        Assert.Equal(snoozeUntil, secondAfter.Occurrence.NextFireAtMs);
    }

    [Fact]
    public async Task IntervalTask_AutoSchedulesNextOnDoneAndOnSkip()
    {
        await _repo.InitializeAsync();
        long createMs = TestVectorPaths.ParseIsoToUtcMs("2026-11-28T09:00:00+08:00");

        TaskItem task = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "换床单",
            TriggerType = TriggerType.Interval,
            IntervalDays = 7,
            TimeOfDayMinutes = 600, // 10:00
            DueAtMs = TestVectorPaths.ParseIsoToUtcMs("2026-11-28T10:00:00+08:00"),
            Timezone = "Asia/Shanghai"
        }, nowMs: createMs);

        IReadOnlyList<Occurrence> initial = await _repo.GetOccurrencesForTaskAsync(task.Id);
        Assert.Single(initial);

        // Complete at 22:45 on Nov 28 -> next should be Dec 5 10:00
        long doneMs = TestVectorPaths.ParseIsoToUtcMs("2026-11-28T22:45:12+08:00");
        OccurrenceActionResult doneRes = await _repo.MarkDoneAsync(initial[0].Id, nowMs: doneMs);

        Assert.Equal(OccurrenceState.Done, doneRes.UpdatedOccurrence.State);
        Assert.NotNull(doneRes.NextIntervalOccurrence);
        long expectedSecondMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-05T10:00:00+08:00");
        Assert.Equal(expectedSecondMs, doneRes.NextIntervalOccurrence!.ScheduledAtMs);
        Assert.Equal($"{task.Id}@{expectedSecondMs}", doneRes.NextIntervalOccurrence.Id);

        // Skip the second occurrence on Dec 6 14:00 -> next should be Dec 13 10:00
        long skipMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-06T14:00:00+08:00");
        OccurrenceActionResult skipRes = await _repo.MarkSkippedAsync(doneRes.NextIntervalOccurrence.Id, nowMs: skipMs);

        Assert.Equal(OccurrenceState.Skipped, skipRes.UpdatedOccurrence.State);
        Assert.NotNull(skipRes.NextIntervalOccurrence);
        long expectedThirdMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-13T10:00:00+08:00");
        Assert.Equal(expectedThirdMs, skipRes.NextIntervalOccurrence!.ScheduledAtMs);
    }

    [Fact]
    public async Task TimerStart_CreatesAlignedOccurrenceAndActionLog()
    {
        await _repo.InitializeAsync();
        long now = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T10:00:00+08:00") + 456;

        TaskItem template = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "煮饭",
            TriggerType = TriggerType.Timer,
            TimerMinutes = 30,
            AckMode = AckMode.Confirm,
            Timezone = "Asia/Shanghai"
        }, nowMs: now);

        Occurrence active = await _repo.StartTimerAsync(template.Id, nowMs: now);
        long expectedDue = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T10:30:00+08:00");
        Assert.Equal(expectedDue, active.ScheduledAtMs);
        Assert.Equal(expectedDue, active.NextFireAtMs);
        Assert.Equal(OccurrenceState.Pending, active.State);

        IReadOnlyList<ActionLog> logs = await _repo.GetActionLogsForOccurrenceAsync(active.Id);
        Assert.Single(logs);
        Assert.Equal(ActionLogType.StartTimer, logs[0].Action);

        IReadOnlyList<OccurrenceWithTask> activeTimers = await _repo.GetActiveTimersAsync();
        Assert.Single(activeTimers);
        Assert.Equal(active.Id, activeTimers[0].Occurrence.Id);
    }

    [Fact]
    public async Task DeadlineLeadReminders_ProgressThroughLeadsToDueToDone()
    {
        await _repo.InitializeAsync();
        long dueMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-10T18:00:00+08:00");
        long createMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T09:00:00+08:00");

        TaskItem deadline = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "交房租",
            TriggerType = TriggerType.Deadline,
            DueAtMs = dueMs,
            AckMode = AckMode.Confirm,
            Timezone = "Asia/Shanghai"
        }.ApplyLeads([1440, 120]), nowMs: createMs);

        Occurrence occ = (await _repo.GetOccurrencesForTaskAsync(deadline.Id)).Single();
        long lead1Ms = TestVectorPaths.ParseIsoToUtcMs("2026-12-09T18:00:00+08:00");
        long lead2Ms = TestVectorPaths.ParseIsoToUtcMs("2026-12-10T16:00:00+08:00");
        Assert.Equal(lead1Ms, occ.NextFireAtMs);

        // Fire first lead (1 day before)
        FireTransitionResult? f1 = await _repo.ProcessFireAsync(occ.Id, firedAtMs: lead1Ms);
        Assert.NotNull(f1);
        Assert.True(f1!.ShouldNotify);
        Assert.True(f1.IsLeadReminder);
        Assert.Equal(1440, f1.LeadMinutesFired);
        Assert.Equal(OccurrenceState.Pending, f1.Updated.State);
        Assert.Equal(lead2Ms, f1.Updated.NextFireAtMs);
        Assert.Equal([1440], f1.Updated.GetFiredLeadIndices());

        // Fire second lead (2 hours before)
        FireTransitionResult? f2 = await _repo.ProcessFireAsync(occ.Id, firedAtMs: lead2Ms);
        Assert.NotNull(f2);
        Assert.True(f2!.IsLeadReminder);
        Assert.Equal(120, f2.LeadMinutesFired);
        Assert.Equal(OccurrenceState.Pending, f2.Updated.State);
        Assert.Equal(dueMs, f2.Updated.NextFireAtMs);
        Assert.Equal([1440, 120], f2.Updated.GetFiredLeadIndices());

        // Fire final due time -> transitions to Fired with nag
        FireTransitionResult? f3 = await _repo.ProcessFireAsync(occ.Id, firedAtMs: dueMs);
        Assert.NotNull(f3);
        Assert.False(f3!.IsLeadReminder);
        Assert.Equal(OccurrenceState.Fired, f3.Updated.State);
        Assert.Equal(1, f3.Updated.NagCount);
        Assert.Equal(dueMs + 10 * 60_000L, f3.Updated.NextFireAtMs);

        // Mark done -> terminal
        OccurrenceActionResult done = await _repo.MarkDoneAsync(occ.Id, nowMs: dueMs + 60_000L);
        Assert.Equal(OccurrenceState.Done, done.UpdatedOccurrence.State);
        Assert.Null(done.UpdatedOccurrence.NextFireAtMs);

        // Reopen -> back to pending
        Occurrence reopened = await _repo.ReopenOccurrenceAsync(occ.Id, nowMs: dueMs + 120_000L);
        Assert.Equal(OccurrenceState.Pending, reopened.State);
    }

    [Fact]
    public async Task Subtasks_Tags_Tombstones_AndStrictHlcLocalSeqMonotonicity()
    {
        await _repo.InitializeAsync();
        long now = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T09:00:00+08:00");

        TagItem workTag = await _repo.CreateOrGetTagAsync("工作", "#2563EB", nowMs: now);
        TagItem urgentTag = await _repo.CreateOrGetTagAsync("重要", "#DC2626", nowMs: now);
        Assert.True(workTag.LocalSeq < urgentTag.LocalSeq);
        Assert.True(HlcClock.CompareOrdinal(workTag.Hlc, urgentTag.Hlc) < 0);

        var sub1 = new SubtaskItem("sub-1", "准备材料", false, 0);
        var sub2 = new SubtaskItem("sub-2", "发邮件确认", false, 1);

        var task = new TaskItem
        {
            Title = "项目评审",
            TriggerType = TriggerType.Once,
            DueAtMs = now + 3600_000L,
            Timezone = "Asia/Shanghai"
        };
        task.SetSubtasks([sub1, sub2]);

        TaskItem created = await _repo.CreateTaskAsync(task, [workTag.Id, urgentTag.Id], nowMs: now);
        Assert.True(created.LocalSeq > urgentTag.LocalSeq);
        Assert.True(HlcClock.CompareOrdinal(urgentTag.Hlc, created.Hlc) < 0);

        IReadOnlyList<TagItem> assignedTags = await _repo.GetTagsForTaskAsync(created.Id);
        Assert.Equal(2, assignedTags.Count);

        // Toggle subtask
        TaskItem toggled = await _repo.ToggleSubtaskAsync(created.Id, "sub-1", nowMs: now);
        Assert.True(toggled.GetSubtasks().Single(s => s.Id == "sub-1").Done);
        Assert.True(toggled.LocalSeq > created.LocalSeq);
        Assert.True(HlcClock.CompareOrdinal(created.Hlc, toggled.Hlc) < 0);

        // Filter by tag
        IReadOnlyList<TaskWithTags> filtered = await _repo.GetTasksAsync(tagId: workTag.Id);
        Assert.Single(filtered);

        // Soft delete (tombstone, never hard-deleted)
        long seqBeforeDelete = await _db.GetCurrentLocalSeqAsync();
        await _repo.SoftDeleteTaskAsync(created.Id, nowMs: now);
        long seqAfterDelete = await _db.GetCurrentLocalSeqAsync();
        Assert.True(seqAfterDelete > seqBeforeDelete);

        Assert.Null(await _repo.GetTaskByIdAsync(created.Id, includeDeleted: false));
        TaskItem? tombstone = await _repo.GetTaskByIdAsync(created.Id, includeDeleted: true);
        Assert.NotNull(tombstone);
        Assert.True(tombstone!.Deleted);

        // Active upcoming fires should exclude deleted task
        IReadOnlyList<OccurrenceWithTask> upcoming = await _repo.GetActiveUpcomingFiresAsync();
        Assert.Empty(upcoming);
    }

    [Fact]
    public async Task ExtendOccurrenceMinutes_ExtendsActiveTimerFromCurrentDueAndOverdueFromNow()
    {
        await _repo.InitializeAsync();
        long startMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T10:00:00+08:00");

        TaskItem template = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "洗衣服",
            TriggerType = TriggerType.Timer,
            TimerMinutes = 45,
            AckMode = AckMode.Alarm,
            CalendarMode = CalendarMode.Off,
            Timezone = "Asia/Shanghai"
        }, nowMs: startMs);

        Occurrence running = await _repo.StartTimerAsync(template.Id, nowMs: startMs);
        long initialDueMs = running.ScheduledAtMs!.Value;
        Assert.Equal(startMs + 45 * 60_000L, initialDueMs);

        // Extending while 40 minutes remain MUST yield +50m from now (initialDueMs + 10m), NOT now + 10m.
        long extendAtMs = startMs + 5 * 60_000L;
        Occurrence extended = await _repo.ExtendOccurrenceMinutesAsync(running.Id, 10, nowMs: extendAtMs);
        Assert.Equal(OccurrenceState.Snoozed, extended.State);
        Assert.Equal(initialDueMs + 10 * 60_000L, extended.SnoozeUntilMs);
        Assert.Equal(initialDueMs + 10 * 60_000L, extended.NextFireAtMs);

        // Extending a second time stacks another +10m onto SnoozeUntilMs.
        Occurrence extendedAgain = await _repo.ExtendOccurrenceMinutesAsync(running.Id, 10, nowMs: extendAtMs + 60_000L);
        Assert.Equal(initialDueMs + 20 * 60_000L, extendedAgain.SnoozeUntilMs);

        // Extending after due time has passed uses now + 10m.
        long overdueNowMs = initialDueMs + 25 * 60_000L;
        Occurrence overdueExtended = await _repo.ExtendOccurrenceMinutesAsync(running.Id, 10, nowMs: overdueNowMs);
        Assert.Equal(overdueNowMs + 10 * 60_000L, overdueExtended.SnoozeUntilMs);
    }

    public void Dispose()
    {
        Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
        try
        {
            if (Directory.Exists(_tempDir))
            {
                Directory.Delete(_tempDir, recursive: true);
            }
        }
        catch (IOException)
        {
            // Ignore transient temp cleanup errors.
        }
    }
}

file static class TestTaskExtensions
{
    public static TaskItem ApplyLeads(this TaskItem task, IEnumerable<int> minutes)
    {
        task.SetLeadReminders(minutes);
        return task;
    }
}
