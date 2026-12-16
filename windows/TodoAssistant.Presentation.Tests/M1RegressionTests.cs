using System.Xml.Linq;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Scheduling;
using TodoAssistant.Core.Settings;
using TodoAssistant.Presentation;
using Xunit;

namespace TodoAssistant.Presentation.Tests;

internal sealed class FakeClock(DateTimeOffset initialUtc) : IClock
{
    public DateTimeOffset UtcNow { get; set; } = initialUtc;
    public void Advance(TimeSpan delta) => UtcNow = UtcNow.Add(delta);
}

internal sealed class FakePowerEvents : IPowerEvents
{
    public event EventHandler? SystemResumed;
    public void RaiseResumed() => SystemResumed?.Invoke(this, EventArgs.Empty);
}

internal sealed class FakeScheduler : IReminderScheduler
{
    private readonly Dictionary<string, ScheduledReminder> _items = new(StringComparer.Ordinal);
    public event EventHandler<ReminderDueEventArgs>? ReminderDue;
    public int TriggerDueCheckCalls { get; private set; }

    public void Start() { }
    public Task StopAsync(CancellationToken cancellationToken = default) => Task.CompletedTask;

    public void Schedule(ScheduledReminder reminder) => _items[reminder.Id] = reminder;
    public bool Cancel(string reminderId) => _items.Remove(reminderId);
    public IReadOnlyList<ScheduledReminder> GetPending() => _items.Values.ToList();
    public void TriggerDueCheck() => TriggerDueCheckCalls++;
    public void Dispose() { }
    public ValueTask DisposeAsync() => ValueTask.CompletedTask;

    public void FireNow(string id, DateTimeOffset firedAtUtc)
    {
        if (_items.TryGetValue(id, out ScheduledReminder? rem))
        {
            _items.Remove(id);
            ReminderDue?.Invoke(this, new ReminderDueEventArgs(rem, firedAtUtc));
        }
    }
}

internal sealed record SentOccurrenceToast(
    string OccurrenceId,
    string Title,
    bool IsLeadReminder,
    bool Silent);

internal sealed record SentSummaryToast(int Count, IReadOnlyList<string> Titles, CatchUpReason Reason);

internal sealed class FakeNotificationSink : INotificationSink
{
    public ToastActivationCoordinator Coordinator { get; }
    public List<SentOccurrenceToast> OccurrenceToasts { get; } = [];
    public List<SentSummaryToast> SummaryToasts { get; } = [];
    public List<(int Count, bool IsTest)> DigestToasts { get; } = [];
    public List<(string Title, string Body)> ConfirmationToasts { get; } = [];
    public List<string> RemovedOccurrenceToasts { get; } = [];
    public List<PendingToastActivation> DeferredActivations { get; } = [];
    public List<PendingToastActivation> ExpiredActivations { get; } = [];

    public FakeNotificationSink(IClock clock)
    {
        Coordinator = new ToastActivationCoordinator(clock);
    }

    public void SetOccurrenceActionHandler(Func<string, string, bool, Task<bool>> handler)
    {
        BindOccurrenceActionHandlerAndReplayAsync(handler).GetAwaiter().GetResult();
    }

    public async Task BindOccurrenceActionHandlerAndReplayAsync(Func<string, string, bool, Task<bool>> handler)
    {
        await Coordinator.BindHandlerAndReplayAsync(
            handler,
            onExpired: item =>
            {
                ExpiredActivations.Add(item);
                return Task.CompletedTask;
            });
    }

    public Task<bool> SendOccurrenceNotificationAsync(
        Occurrence occurrence,
        TaskItem task,
        bool isLeadReminder,
        int? leadMinutesFired,
        bool silent = false)
    {
        OccurrenceToasts.Add(new SentOccurrenceToast(occurrence.Id, task.Title, isLeadReminder, silent));
        return Task.FromResult(true);
    }

    public Task<bool> SendCatchUpSummaryNotificationAsync(
        int missedCount,
        IReadOnlyList<string> topTitles,
        CatchUpReason reason = CatchUpReason.SleepResume)
    {
        SummaryToasts.Add(new SentSummaryToast(missedCount, topTitles.ToList(), reason));
        return Task.FromResult(true);
    }

    public Task<bool> SendMissedDigestNotificationAsync(int count, IReadOnlyList<string> topTitles, bool isTest = false)
    {
        DigestToasts.Add((count, isTest));
        return Task.FromResult(true);
    }

    public Task<bool> SendActionConfirmationToastAsync(string title, string body)
    {
        ConfirmationToasts.Add((title, body));
        return Task.FromResult(true);
    }

    public void RemoveOccurrenceToast(string occurrenceId) => RemovedOccurrenceToasts.Add(occurrenceId);
}

internal sealed class AssertingUiDispatcher : IUiDispatcher
{
    private readonly int _uiThreadId;
    public int RunOnUiAsyncCount { get; private set; }
    public bool HasThreadAccess => Environment.CurrentManagedThreadId == _uiThreadId;

    public AssertingUiDispatcher()
    {
        _uiThreadId = Environment.CurrentManagedThreadId;
    }

    public void RunOnUi(Action action) => action();

    public async Task RunOnUiAsync(Func<Task> action)
    {
        RunOnUiAsyncCount++;
        // Simulate marshalling back onto dedicated UI execution context
        await action().ConfigureAwait(false);
    }
}

public sealed class M1RegressionTests : IDisposable
{
    private readonly string _tempDir;

    public M1RegressionTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"ta-pres-test-{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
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
            // Ignore temp cleanup errors.
        }
    }

    private async Task<(TodoRepository Repo, SettingsStore Store, AppSettings Settings)> CreateRepoAsync()
    {
        var store = new SettingsStore(_tempDir);
        AppSettings settings = store.LoadOrCreate();
        var db = new AppDatabase(AppPaths.GetDatabasePath(_tempDir));
        var repo = new TodoRepository(db, new HlcClock(settings.DeviceId));
        await repo.InitializeAsync();
        return (repo, store, settings);
    }

    // S-01: Cold-start activation arrives BEFORE orchestrator binds handler -> queued & replayed in order.
    [Fact]
    public async Task Orchestrator_ColdStartActivation_IsReplayedAfterHandlerBound()
    {
        (TodoRepository repo, SettingsStore store, AppSettings settings) = await CreateRepoAsync();
        DateTimeOffset now = new(2026, 12, 16, 10, 0, 0, TimeSpan.FromHours(8));
        var clock = new FakeClock(now);
        var sink = new FakeNotificationSink(clock);
        var scheduler = new FakeScheduler();
        var power = new FakePowerEvents();

        TaskItem task = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "冷启动完成测试",
            TriggerType = TriggerType.Once,
            DueAtMs = now.AddMinutes(-5).ToUnixTimeMilliseconds(),
            AckMode = AckMode.Confirm
        }, nowMs: now.AddHours(-1).ToUnixTimeMilliseconds());

        string occId = $"{task.Id}@{task.DueAtMs}";

        // Simulate COM activation arriving BEFORE orchestrator.StartAsync() binds handler!
        (bool dispatched, bool showMain, bool deferred) = await sink.Coordinator.DispatchOrEnqueueAsync(
            "occ_done",
            occId,
            isColdStart: true,
            onDeferred: item =>
            {
                sink.DeferredActivations.Add(item);
                return Task.CompletedTask;
            });

        Assert.False(dispatched);
        Assert.False(showMain);
        Assert.True(deferred);
        Assert.Single(sink.DeferredActivations);

        using var orchestrator = new ReminderOrchestratorCore(
            repo, scheduler, sink, power, settings, store, clock, () => "Asia/Shanghai");
        await orchestrator.StartAsync(enableBackgroundTimers: false);

        OccurrenceWithTask? after = await repo.GetOccurrenceWithTaskAsync(occId);
        Assert.NotNull(after);
        Assert.Equal(OccurrenceState.Done, after!.Occurrence.State);
        Assert.Single(sink.ConfirmationToasts);
        Assert.Contains("冷启动完成测试", sink.ConfirmationToasts[0].Body);
    }

    // S-01 expiry: Queued cold-start activation older than 30s is dropped rather than mutating stale state.
    [Fact]
    public async Task ToastActivationCoordinator_ExpiredEntry_IsDroppedOnReplay()
    {
        DateTimeOffset t0 = new(2026, 12, 16, 10, 0, 0, TimeSpan.FromHours(8));
        var clock = new FakeClock(t0);
        var coord = new ToastActivationCoordinator(clock, TimeSpan.FromSeconds(30));

        await coord.DispatchOrEnqueueAsync("occ_done", "stale-occ", isColdStart: true);
        clock.Advance(TimeSpan.FromSeconds(35));

        int handlerCalls = 0;
        int expiredCalls = 0;
        await coord.BindHandlerAndReplayAsync(
            (_, _, _) => { handlerCalls++; return Task.FromResult(false); },
            onExpired: _ => { expiredCalls++; return Task.CompletedTask; });

        Assert.Equal(0, handlerCalls);
        Assert.Equal(1, expiredCalls);
    }

    // S-02 (D5): Quiet hours 23:00-07:00, confirm task starts 22:55 with 10m nag:
    // - 22:55 fires normally (non-silent), nextFire=23:05
    // - 23:05 fires inside quiet hours -> silent non-popup notification, NagCount increments to 2, nextFire deferred to 07:00 (NOT 23:15, never exhausts to MISSED!)
    // - 07:00 fires normally (non-silent), NagCount=3
    [Fact]
    public async Task Orchestrator_QuietHours_DeliversSilentAndDefersNag()
    {
        (TodoRepository repo, SettingsStore store, AppSettings settings) = await CreateRepoAsync();
        settings.QuietHoursEnabled = true;
        settings.QuietHoursStartMinutes = 23 * 60;
        settings.QuietHoursEndMinutes = 7 * 60;
        settings.QuietHoursAllowAlarmBypass = true;
        store.Save(settings);

        DateTimeOffset t2255 = new(2026, 12, 16, 22, 55, 0, TimeSpan.FromHours(8));
        DateTimeOffset t2305 = new(2026, 12, 16, 23, 5, 0, TimeSpan.FromHours(8));
        DateTimeOffset t0700 = new(2026, 12, 17, 7, 0, 0, TimeSpan.FromHours(8));

        var clock = new FakeClock(t2255.AddMinutes(-10));
        var sink = new FakeNotificationSink(clock);
        var scheduler = new FakeScheduler();
        var power = new FakePowerEvents();

        var task = new TaskItem
        {
            Title = "睡前关门窗",
            TriggerType = TriggerType.Once,
            DueAtMs = t2255.ToUnixTimeMilliseconds(),
            Timezone = "Asia/Shanghai",
            AckMode = AckMode.Confirm
        };
        task.SetNagPolicy(new NagPolicy(IntervalMinutes: 10, MaxCount: 4, GraceMinutes: 120));
        await repo.CreateTaskAsync(task, nowMs: clock.UtcNow.ToUnixTimeMilliseconds());
        string occId = $"{task.Id}@{task.DueAtMs}";

        using var orchestrator = new ReminderOrchestratorCore(
            repo, scheduler, sink, power, settings, store, clock, () => "Asia/Shanghai");
        await orchestrator.StartAsync(enableBackgroundTimers: false);

        // 22:55 initial due fire -> normal popup
        clock.UtcNow = t2255;
        await orchestrator.ProcessDueOccurrenceAsync(occId, t2255.ToUnixTimeMilliseconds());
        Assert.Single(sink.OccurrenceToasts);
        Assert.False(sink.OccurrenceToasts[0].Silent);

        // 23:05 second nag inside quiet hours -> silent delivery + NextFireAtMs deferred to 07:00
        clock.UtcNow = t2305;
        await orchestrator.ProcessDueOccurrenceAsync(occId, t2305.ToUnixTimeMilliseconds());
        Assert.Equal(2, sink.OccurrenceToasts.Count);
        Assert.True(sink.OccurrenceToasts[1].Silent);

        OccurrenceWithTask? duringQuiet = await repo.GetOccurrenceWithTaskAsync(occId);
        Assert.NotNull(duringQuiet);
        Assert.Equal(OccurrenceState.Fired, duringQuiet!.Occurrence.State);
        Assert.Equal(2, duringQuiet.Occurrence.NagCount);
        Assert.Equal(t0700.ToUnixTimeMilliseconds(), duringQuiet.Occurrence.NextFireAtMs);

        // 07:00 quiet hours ended -> normal popup resumes, never became MISSED overnight!
        clock.UtcNow = t0700;
        await orchestrator.ProcessDueOccurrenceAsync(occId, t0700.ToUnixTimeMilliseconds());
        Assert.Equal(3, sink.OccurrenceToasts.Count);
        Assert.False(sink.OccurrenceToasts[2].Silent);

        OccurrenceWithTask? afterQuiet = await repo.GetOccurrenceWithTaskAsync(occId);
        Assert.Equal(3, afterQuiet!.Occurrence.NagCount);
        Assert.Equal(OccurrenceState.Fired, afterQuiet.Occurrence.State);
    }

    // S-02 (D5) digest deferral: Digest scheduled at 06:30 inside 23:00-07:00 quiet hours defers to 07:00.
    [Fact]
    public async Task Orchestrator_DailyDigestInsideQuietHours_DeferredToQuietEnd()
    {
        (TodoRepository repo, SettingsStore store, AppSettings settings) = await CreateRepoAsync();
        settings.QuietHoursEnabled = true;
        settings.QuietHoursStartMinutes = 23 * 60;
        settings.QuietHoursEndMinutes = 7 * 60;
        settings.MissedSummaryEnabled = true;
        settings.MissedSummaryTimeMinutes = 6 * 60 + 30;
        store.Save(settings);

        DateTimeOffset t0600 = new(2026, 12, 17, 6, 0, 0, TimeSpan.FromHours(8));
        DateTimeOffset t0700 = new(2026, 12, 17, 7, 0, 0, TimeSpan.FromHours(8));
        var clock = new FakeClock(t0600);
        var sink = new FakeNotificationSink(clock);

        using var orchestrator = new ReminderOrchestratorCore(
            repo, new FakeScheduler(), sink, new FakePowerEvents(), settings, store, clock, () => "Asia/Shanghai");

        long effectiveMs = orchestrator.ComputeEffectiveNextDigestFireMs(t0600.ToUnixTimeMilliseconds(), "Asia/Shanghai");
        Assert.Equal(t0700.ToUnixTimeMilliseconds(), effectiveMs);
    }

    // S-04: Sleep resume with 5 due occurrences produces exactly ONE summary Toast (zero individual burst).
    [Fact]
    public async Task Orchestrator_Resume_ProducesSingleSummaryToast()
    {
        (TodoRepository repo, SettingsStore store, AppSettings settings) = await CreateRepoAsync();
        DateTimeOffset baseTime = new(2026, 12, 16, 14, 0, 0, TimeSpan.FromHours(8));
        var clock = new FakeClock(baseTime);
        var sink = new FakeNotificationSink(clock);
        var scheduler = new FakeScheduler();
        var power = new FakePowerEvents();

        for (int i = 1; i <= 5; i++)
        {
            await repo.CreateTaskAsync(new TaskItem
            {
                Title = $"休眠期间任务 {i}",
                TriggerType = TriggerType.Once,
                DueAtMs = baseTime.AddMinutes(i * 10).ToUnixTimeMilliseconds(),
                AckMode = AckMode.Confirm
            }, nowMs: baseTime.ToUnixTimeMilliseconds());
        }

        using var orchestrator = new ReminderOrchestratorCore(
            repo, scheduler, sink, power, settings, store, clock, () => "Asia/Shanghai");
        await orchestrator.StartAsync(enableBackgroundTimers: false);

        // Simulate PC sleeping for 2 hours and resuming
        clock.Advance(TimeSpan.FromHours(2));
        await orchestrator.HandleCatchUpAsync(CatchUpReason.SleepResume);

        Assert.Empty(sink.OccurrenceToasts);
        Assert.Single(sink.SummaryToasts);
        Assert.Equal(5, sink.SummaryToasts[0].Count);
        Assert.Equal(CatchUpReason.SleepResume, sink.SummaryToasts[0].Reason);
    }

    // N-17: Completing an occurrence locally immediately removes its stale Toast.
    [Fact]
    public async Task Orchestrator_LocalDone_RemovesToast()
    {
        (TodoRepository repo, SettingsStore store, AppSettings settings) = await CreateRepoAsync();
        DateTimeOffset now = new(2026, 12, 16, 11, 0, 0, TimeSpan.FromHours(8));
        var clock = new FakeClock(now);
        var sink = new FakeNotificationSink(clock);
        var scheduler = new FakeScheduler();
        var power = new FakePowerEvents();

        TaskItem task = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "本地完成撤Toast",
            TriggerType = TriggerType.Once,
            DueAtMs = now.AddMinutes(30).ToUnixTimeMilliseconds(),
            AckMode = AckMode.Confirm
        }, nowMs: now.ToUnixTimeMilliseconds());

        string occId = $"{task.Id}@{task.DueAtMs}";
        using var orchestrator = new ReminderOrchestratorCore(
            repo, scheduler, sink, power, settings, store, clock, () => "Asia/Shanghai");
        await orchestrator.StartAsync(enableBackgroundTimers: false);

        await repo.MarkDoneAsync(occId, nowMs: now.AddMinutes(31).ToUnixTimeMilliseconds());
        Assert.Contains(occId, sink.RemovedOccurrenceToasts);
    }

    // S-05: Concurrent calls to TryAcquireDedupSlot with same key yield exactly one winner.
    [Fact]
    public async Task ToastActivationCoordinator_AtomicDedup_AllowsExactlyOneWinner()
    {
        var clock = new FakeClock(new DateTimeOffset(2026, 12, 16, 12, 0, 0, TimeSpan.Zero));
        var coord = new ToastActivationCoordinator(clock);

        Task<bool>[] tasks = Enumerable.Range(0, 16)
            .Select(_ => Task.Run(() => coord.TryAcquireDedupSlot("occ_done|id1|raw")))
            .ToArray();
        bool[] results = await Task.WhenAll(tasks);

        Assert.Equal(1, results.Count(x => x));
    }

    // S-07: Voice transcription updates InputText and invokes ParseInputAsync sequentially via UI dispatcher.
    [Fact]
    public async Task AiFlow_VoiceTranscript_ParsesNewTextOnUiThread()
    {
        var dispatcher = new AssertingUiDispatcher();
        var flow = new AiVoiceFlowCoordinator(dispatcher);
        string inputText = "old-stale-text";
        string? parsedTextObserved = null;

        byte[] fakeWav = new byte[128];
        bool ok = await flow.TranscribeAndParseAsync(
            fakeWav,
            transcribeAsync: async (_, _) =>
            {
                await Task.Delay(5);
                return new AsrTranscriptionResult("明天下午三点开会", 3200);
            },
            setInputTextOnUi: t => inputText = t,
            parseInputOnUiAsync: () =>
            {
                parsedTextObserved = inputText;
                return Task.CompletedTask;
            });

        Assert.True(ok);
        Assert.Equal("明天下午三点开会", parsedTextObserved);
        Assert.Equal(1, dispatcher.RunOnUiAsyncCount);
    }

    // S-08: Second concurrent dialog attempt returns null immediately without throwing.
    [Fact]
    public async Task DialogService_SecondShow_ReturnsNullWithoutThrow()
    {
        var gate = new DialogConcurrencyGate();
        var firstEntered = new TaskCompletionSource();
        var releaseFirst = new TaskCompletionSource();

        Task<int?> firstTask = gate.RunExclusiveAsync(async () =>
        {
            firstEntered.SetResult();
            await releaseFirst.Task;
            return 1;
        });

        await firstEntered.Task;
        Assert.True(gate.IsOpen);

        int? secondResult = await gate.RunExclusiveAsync(() => Task.FromResult(2));
        Assert.Null(secondResult);

        releaseFirst.SetResult();
        int? firstResult = await firstTask;
        Assert.Equal(1, firstResult);
        Assert.False(gate.IsOpen);
    }

    // N-24: Truncation preserves UTF-16 emoji surrogate pairs and strips invalid XML 1.0 control chars.
    [Fact]
    public void ToastTextHelper_PreservesEmojiAndValidXml()
    {
        string input = new string('A', 89) + "😀🎉\u0000\u000B\u001F";
        string? truncated = ToastTextHelper.TruncatePreview(input, maxTextElements: 90);

        Assert.NotNull(truncated);
        Assert.EndsWith("😀…", truncated);
        // Must parse cleanly as valid XML
        var el = new XElement("text", truncated);
        Assert.Contains("😀", el.Value);
    }
}
