using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Settings;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class M3CoreTests : IDisposable
{
    private readonly string _tempDir;

    public M3CoreTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"todoassistant-m3-core-{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        SqliteConnection.ClearAllPools();
        try
        {
            if (Directory.Exists(_tempDir)) Directory.Delete(_tempDir, recursive: true);
        }
        catch { }
    }

    private async Task<TodoRepository> CreateRepoAsync()
    {
        var db = new AppDatabase(Path.Combine(_tempDir, $"{Guid.NewGuid():N}.db"));
        var repo = new TodoRepository(db, new HlcClock("dev-m3-test"));
        await repo.InitializeAsync();
        return repo;
    }

    [Fact]
    public void QuickAddInlineParser_ExtractsScheduleAckAndCleanedTitle()
    {
        long nowMs = DateTimeOffset.Parse("2026-06-15T10:00:00+08:00").ToUnixTimeMilliseconds();
        InlineQuickAddPreview? preview = QuickAddInlineParser.TryParse("明天下午3点开会，强提醒", nowMs, "Asia/Shanghai");

        Assert.NotNull(preview);
        Assert.True(preview.HasScheduleSignal);
        Assert.True(preview.HasAckSignal);
        Assert.Equal(AckMode.Alarm, preview.DetectedAckMode);
        Assert.Equal(TriggerType.Once, preview.TriggerType);
        Assert.NotNull(preview.DueAtMs);
        Assert.DoesNotContain("强提醒", preview.CleanedTitle);
    }

    [Fact]
    public async Task TagPalette_AutoPicksLeastUsedColorAcrossEightPaletteColors()
    {
        TodoRepository repo = await CreateRepoAsync();
        var colors = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        for (int i = 0; i < TagPalette.Colors.Length; i++)
        {
            TagItem tag = await repo.CreateOrGetTagAsync($"标签{i}", colorHex: null);
            colors.Add(tag.ColorHex);
        }

        // All 8 canonical iOS palette colors should be used once before any repeats (U-07 / N-16).
        Assert.Equal(TagPalette.Colors.Length, colors.Count);
    }

    [Fact]
    public async Task ReopenOccurrence_WritesUndoAndFromPayloadPerN61()
    {
        TodoRepository repo = await CreateRepoAsync();
        long nowMs = DateTimeOffset.Parse("2026-06-15T10:00:00+08:00").ToUnixTimeMilliseconds();
        TaskItem task = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "提交周报",
            TriggerType = TriggerType.Once,
            DueAtMs = nowMs + 3_600_000L
        }, nowMs: nowMs);

        IReadOnlyList<Occurrence> occs = await repo.GetOccurrencesForTaskAsync(task.Id);
        string occId = Assert.Single(occs).Id;

        await repo.MarkDoneAsync(occId, nowMs + 1000L);
        await repo.ReopenOccurrenceAsync(occId, nowMs + 2000L, isUndo: true);

        IReadOnlyList<ActionLog> logs = await repo.GetActionLogsForTaskAsync(task.Id);
        ActionLog reopenLog = Assert.Single(logs, l => l.Action == ActionLogType.Reopen);
        Assert.NotNull(reopenLog.PayloadJson);
        Assert.Contains("\"undo\":true", reopenLog.PayloadJson);
        Assert.Contains("\"from\":\"done\"", reopenLog.PayloadJson);
    }

    [Fact]
    public async Task RestoreDeletedTask_RevivesTaskTagLinksAndActiveOccurrences()
    {
        TodoRepository repo = await CreateRepoAsync();
        long nowMs = DateTimeOffset.Parse("2026-06-15T10:00:00+08:00").ToUnixTimeMilliseconds();
        TagItem workTag = await repo.CreateOrGetTagAsync("工作", colorHex: null, nowMs: nowMs);

        TaskItem task = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "准备评审",
            TriggerType = TriggerType.Once,
            DueAtMs = nowMs + 7_200_000L
        }, tagIds: [workTag.Id], nowMs: nowMs);

        await repo.SoftDeleteTaskAsync(task.Id, nowMs + 1000L);
        Assert.Null(await repo.GetTaskByIdAsync(task.Id, includeDeleted: false));

        TaskItem? restored = await repo.RestoreDeletedTaskAsync(task.Id, [workTag.Id], nowMs + 2000L);
        Assert.NotNull(restored);
        Assert.False(restored.Deleted);

        IReadOnlyList<TagItem> restoredTags = await repo.GetTagsForTaskAsync(task.Id);
        Assert.Single(restoredTags, t => t.Id == workTag.Id);

        IReadOnlyList<Occurrence> restoredOccs = await repo.GetOccurrencesForTaskAsync(task.Id, includeDeleted: false);
        Assert.NotEmpty(restoredOccs);
    }

    [Fact]
    public async Task ScheduleInboxAndRevertToInbox_RoundTripsCleanly()
    {
        TodoRepository repo = await CreateRepoAsync();
        long nowMs = DateTimeOffset.Parse("2026-06-15T10:00:00+08:00").ToUnixTimeMilliseconds();
        TaskItem inbox = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "整理照片",
            TriggerType = TriggerType.Inbox
        }, nowMs: nowMs);

        long targetMs = nowMs + 3_600_000L;
        TaskItem? scheduled = await repo.ScheduleInboxTaskAsync(inbox.Id, targetMs, nowMs: nowMs + 1000L);
        Assert.NotNull(scheduled);
        Assert.Equal(TriggerType.Once, scheduled.TriggerType);
        Assert.Equal(targetMs, scheduled.DueAtMs);

        TaskItem? reverted = await repo.RevertTaskToInboxAsync(inbox.Id, nowMs: nowMs + 2000L);
        Assert.NotNull(reverted);
        Assert.Equal(TriggerType.Inbox, reverted.TriggerType);
        Assert.Null(reverted.DueAtMs);
        Assert.Equal(CalendarMode.Off, reverted.CalendarMode);
    }

    [Fact]
    public async Task GetTasksAsync_SortsByEffectiveNextFireTimeThenInboxThenArchived()
    {
        TodoRepository repo = await CreateRepoAsync();
        long nowMs = DateTimeOffset.Parse("2026-06-15T10:00:00+08:00").ToUnixTimeMilliseconds();

        TaskItem later = await repo.CreateTaskAsync(new TaskItem { Title = "后提醒", TriggerType = TriggerType.Once, DueAtMs = nowMs + 7_200_000L }, nowMs: nowMs);
        TaskItem sooner = await repo.CreateTaskAsync(new TaskItem { Title = "先提醒", TriggerType = TriggerType.Once, DueAtMs = nowMs + 1_800_000L }, nowMs: nowMs + 100);
        TaskItem inbox = await repo.CreateTaskAsync(new TaskItem { Title = "收件箱项", TriggerType = TriggerType.Inbox }, nowMs: nowMs + 200);
        TaskItem archived = await repo.CreateTaskAsync(new TaskItem { Title = "已归档项", TriggerType = TriggerType.Once, DueAtMs = nowMs + 600_000L }, nowMs: nowMs + 300);
        await repo.SetTaskArchivedAsync(archived.Id, true, nowMs: nowMs + 400);

        Assert.Equal(1, await repo.GetArchivedTaskCountAsync());

        IReadOnlyList<TaskWithTags> list = await repo.GetTasksAsync(includeArchived: true);
        Assert.Equal(["先提醒", "后提醒", "收件箱项", "已归档项"], list.Select(x => x.Task.Title).ToArray());
        Assert.NotNull(later);
        Assert.NotNull(sooner);
        Assert.NotNull(inbox);
    }

    [Fact]
    public async Task BatchOperationsAndSnoozeRestore_WorkAtomically()
    {
        TodoRepository repo = await CreateRepoAsync();
        long nowMs = DateTimeOffset.Parse("2026-06-15T10:00:00+08:00").ToUnixTimeMilliseconds();

        TaskItem t1 = await repo.CreateTaskAsync(new TaskItem { Title = "A", TriggerType = TriggerType.Once, DueAtMs = nowMs - 3_600_000L }, nowMs: nowMs);
        TaskItem t2 = await repo.CreateTaskAsync(new TaskItem { Title = "B", TriggerType = TriggerType.Once, DueAtMs = nowMs - 1_800_000L }, nowMs: nowMs);
        string o1 = (await repo.GetOccurrencesForTaskAsync(t1.Id))[0].Id;
        string o2 = (await repo.GetOccurrencesForTaskAsync(t2.Id))[0].Id;

        long tonightMs = nowMs + 36_000_000L;
        var snaps = await repo.SnoozeMultipleAsync([o1, o2], tonightMs, nowMs);
        Assert.Equal(2, snaps.Count);

        foreach (var s in snaps)
        {
            Occurrence? restored = await repo.RestoreSnoozeStateAsync(s.OccurrenceId, s.PrevState, s.PrevSnoozeUntilMs, s.PrevNextFireAtMs, s.PrevNagCount, nowMs + 1000L);
            Assert.NotNull(restored);
            Assert.Equal(s.PrevState, restored.State);
            Assert.Equal(s.PrevSnoozeUntilMs, restored.SnoozeUntilMs);
        }

        IReadOnlyList<string> doneIds = await repo.MarkMultipleDoneAsync([o1, o2], nowMs + 2000L);
        Assert.Equal(2, doneIds.Count);
    }

    [Fact]
    public void SettingsStore_PersistsM3FieldsCorrectly()
    {
        var store = new SettingsStore(Path.Combine(_tempDir, "settings.json"));
        AppSettings s = store.LoadOrCreate();
        s.TimerDefaultAckMode = "alarm";
        s.QuickAddDefaultPreset = "weekend";
        s.SetDefaultLeadReminders([1440, 30]);
        s.QuickAddHotkey = "Ctrl+Alt+N";
        s.CloseWindowBehavior = "exit";
        s.WindowX = 120;
        s.WindowY = 80;
        s.WindowWidth = 1280;
        s.WindowHeight = 820;
        s.WindowMaximized = true;
        s.LastPageTag = "plan";
        s.ExperimentalDetailPane = false;
        store.Save(s);

        AppSettings loaded = store.LoadOrCreate();
        Assert.Equal("alarm", loaded.TimerDefaultAckMode);
        Assert.Equal("weekend", loaded.QuickAddDefaultPreset);
        Assert.Equal([1440, 30], loaded.GetDefaultLeadReminders());
        Assert.Equal("Ctrl+Alt+N", loaded.QuickAddHotkey);
        Assert.Equal("exit", loaded.CloseWindowBehavior);
        Assert.Equal(1280, loaded.WindowWidth);
        Assert.True(loaded.WindowMaximized);
        Assert.Equal("plan", loaded.LastPageTag);
        Assert.False(loaded.ExperimentalDetailPane);
    }
}
