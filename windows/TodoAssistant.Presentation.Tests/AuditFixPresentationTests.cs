using System.Xml.Linq;
using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Scheduling;
using TodoAssistant.Core.Settings;
using TodoAssistant.Presentation;
using Xunit;

namespace TodoAssistant.Presentation.Tests;

/// <summary>
/// Regression tests covering Presentation/Orchestrator/Toast audit fixes (P1-3, P1-11, P2-10).
/// </summary>
public sealed class AuditFixPresentationTests : IDisposable
{
    private readonly string _tempDir;

    public AuditFixPresentationTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"ta-pres-auditfix-{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        SqliteConnection.ClearAllPools();
        try
        {
            if (Directory.Exists(_tempDir))
            {
                Directory.Delete(_tempDir, recursive: true);
            }
        }
        catch
        {
            // Ignore temp cleanup race.
        }
    }

    // P1-3: When Daily Digest time falls inside Quiet Hours and app starts/recomputes after digest time
    // but before Quiet Hours end, the digest must be scheduled for today's quiet end (not skipped to tomorrow!).
    [Fact]
    public async Task Orchestrator_QuietHoursDeferredDigest_SchedulesTodayAtQuietEnd()
    {
        var store = new SettingsStore(_tempDir);
        AppSettings settings = store.LoadOrCreate();
        settings.MissedSummaryEnabled = true;
        settings.MissedSummaryTimeMinutes = 7 * 60; // 07:00
        settings.QuietHoursEnabled = true;
        settings.QuietHoursStartMinutes = 23 * 60;
        settings.QuietHoursEndMinutes = 8 * 60; // 08:00 (digest 07:00 is inside Quiet Hours)
        settings.LastDigestDateIso = null;
        store.Save(settings);

        var db = new AppDatabase(AppPaths.GetDatabasePath(_tempDir));
        var repo = new TodoRepository(db, new HlcClock(settings.DeviceId));
        await repo.InitializeAsync();

        // Current time: 07:30 (+08:00) -> past 07:00 digest, still inside Quiet Hours until 08:00!
        DateTimeOffset now = new(2026, 12, 16, 7, 30, 0, TimeSpan.FromHours(8));
        long nowMs = now.ToUnixTimeMilliseconds();
        long expectedQuietEndMs = new DateTimeOffset(2026, 12, 16, 8, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();

        var clock = new FakeClock(now);
        var sink = new FakeNotificationSink(clock);
        var scheduler = new FakeScheduler();
        var power = new FakePowerEvents();

        using var orchestrator = new ReminderOrchestratorCore(
            repo, scheduler, sink, power, settings, store, clock, () => "Asia/Shanghai");

        long nextDigestFireMs = orchestrator.ComputeEffectiveNextDigestFireMs(nowMs, "Asia/Shanghai");
        Assert.Equal(expectedQuietEndMs, nextDigestFireMs);
    }

    // P1-11: Simultaneous normal due reminders (>= 4) collapse into summary with CatchUpReason.SimultaneousDue
    // rather than misleading "AppNotRunning" (应用未运行时错过).
    [Fact]
    public async Task Orchestrator_SimultaneousDueBurst_UsesSimultaneousDueReason()
    {
        var store = new SettingsStore(_tempDir);
        AppSettings settings = store.LoadOrCreate();
        settings.QuietHoursEnabled = false;
        settings.MissedSummaryEnabled = false;
        store.Save(settings);

        var db = new AppDatabase(AppPaths.GetDatabasePath(_tempDir));
        var repo = new TodoRepository(db, new HlcClock(settings.DeviceId));
        await repo.InitializeAsync();

        DateTimeOffset now = new(2026, 12, 16, 10, 0, 0, TimeSpan.FromHours(8));
        long createdMs = now.AddMinutes(-10).ToUnixTimeMilliseconds();
        long dueMs = now.ToUnixTimeMilliseconds();

        for (int i = 1; i <= 5; i++)
        {
            await repo.CreateTaskAsync(new TaskItem
            {
                Title = $"整点任务 {i}",
                TriggerType = TriggerType.Once,
                DueAtMs = dueMs,
                Timezone = "Asia/Shanghai",
                AckMode = AckMode.Confirm
            }, nowMs: createdMs);
        }

        var clock = new FakeClock(now.AddMinutes(-5));
        var sink = new FakeNotificationSink(clock);
        var scheduler = new FakeScheduler();
        var power = new FakePowerEvents();

        using var orchestrator = new ReminderOrchestratorCore(
            repo, scheduler, sink, power, settings, store, clock, () => "Asia/Shanghai");
        await orchestrator.StartAsync(enableBackgroundTimers: false);

        // Advance clock to exact due time (10:00:00) and fire first reminder -> triggers simultaneous burst summary
        clock.UtcNow = now;
        ScheduledReminder first = scheduler.GetPending().First();
        scheduler.FireNow(first.Id, now);

        // Wait briefly for async fire processing
        for (int attempt = 0; attempt < 40 && sink.SummaryToasts.Count == 0; attempt++)
        {
            await Task.Delay(25);
        }

        SentSummaryToast summary = Assert.Single(sink.SummaryToasts);
        Assert.Equal(5, summary.Count);
        Assert.Equal(CatchUpReason.SimultaneousDue, summary.Reason);
    }

    // P2-10: Timer + AckMode.Notify auto-completes on fire, so toast must emit single "知道了" (occ_ack) without no-op +5/+10 buttons.
    [Fact]
    public void ToastPayloadBuilder_TimerNotify_EmitsAckOnlyWithoutExtendButtons()
    {
        long nowMs = new DateTimeOffset(2026, 12, 16, 15, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        var occ = new Occurrence { Id = "occ-timer-notify", TaskId = "task-tn", ScheduledAtMs = nowMs };
        var task = new TaskItem
        {
            Id = "task-tn",
            Title = "泡绿茶",
            TriggerType = TriggerType.Timer,
            TimerMinutes = 3,
            AckMode = AckMode.Notify
        };

        string xml = ToastPayloadBuilder.BuildOccurrenceToastXml(
            occ, task, isLeadReminder: false, subtitle: "计时结束", notesPreview: null,
            silent: false, alarmLoopSound: "Alarm", privacyHideTitle: false, nowMs: nowMs, timezone: "Asia/Shanghai");

        XDocument doc = XDocument.Parse(xml);
        string[] args = doc.Descendants("action").Select(a => a.Attribute("arguments")?.Value ?? "").ToArray();
        Assert.Single(args);
        Assert.Contains("action=occ_ack", args[0]);
        Assert.DoesNotContain(args, a => a.Contains("occ_extend5"));
        Assert.DoesNotContain(args, a => a.Contains("occ_extend10"));
        Assert.DoesNotContain(args, a => a.Contains("occ_done"));
    }

    // Stage 2 / P1-11: AlarmRingDurationSeconds helper enables ring timeout only for non-silent, non-lead looping alarms and clamps to [5s, 180s].
    [Fact]
    public void ToastPayloadBuilder_AlarmRingDuration_EnforcedOnlyForLoopingNonSilentAlarms_AndClamped5To180()
    {
        Assert.True(ToastPayloadBuilder.ShouldEnforceAlarmRingDuration(silent: false, isLeadReminder: false, AckMode.Alarm, "Alarm"));
        Assert.True(ToastPayloadBuilder.ShouldEnforceAlarmRingDuration(silent: false, isLeadReminder: false, AckMode.Alarm, "Alarm5"));
        Assert.False(ToastPayloadBuilder.ShouldEnforceAlarmRingDuration(silent: true, isLeadReminder: false, AckMode.Alarm, "Alarm"));
        Assert.False(ToastPayloadBuilder.ShouldEnforceAlarmRingDuration(silent: false, isLeadReminder: true, AckMode.Alarm, "Alarm"));
        Assert.False(ToastPayloadBuilder.ShouldEnforceAlarmRingDuration(silent: false, isLeadReminder: false, AckMode.Confirm, "Alarm"));
        Assert.False(ToastPayloadBuilder.ShouldEnforceAlarmRingDuration(silent: false, isLeadReminder: false, AckMode.Alarm, "Default"));

        Assert.Equal(TimeSpan.FromSeconds(5), ToastPayloadBuilder.ResolveAlarmRingDuration(1));
        Assert.Equal(TimeSpan.FromSeconds(30), ToastPayloadBuilder.ResolveAlarmRingDuration(30));
        Assert.Equal(TimeSpan.FromSeconds(180), ToastPayloadBuilder.ResolveAlarmRingDuration(999));
    }

    // P2-17: Cold-start Toast "done" action replays deterministically BEFORE HandleCatchUpAsync runs,
    // so an overdue occurrence completed via cold-start Toast is NOT misreported as missed on startup.
    [Fact]
    public async Task Orchestrator_ColdStartToastDone_ReplaysBeforeCatchUp_AndDoesNotReportMissed()
    {
        var store = new SettingsStore(_tempDir);
        AppSettings settings = store.LoadOrCreate();
        settings.QuietHoursEnabled = false;
        settings.MissedSummaryEnabled = false;
        store.Save(settings);

        var db = new AppDatabase(AppPaths.GetDatabasePath(_tempDir));
        var repo = new TodoRepository(db, new HlcClock(settings.DeviceId));
        await repo.InitializeAsync();

        DateTimeOffset dueTime = new(2026, 12, 16, 10, 0, 0, TimeSpan.FromHours(8));
        DateTimeOffset wakeTime = dueTime.AddMinutes(15);

        TaskItem task = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "冷启动已点完成的任务",
            TriggerType = TriggerType.Once,
            DueAtMs = dueTime.ToUnixTimeMilliseconds(),
            Timezone = "Asia/Shanghai",
            AckMode = AckMode.Confirm
        }, nowMs: dueTime.AddMinutes(-30).ToUnixTimeMilliseconds());

        Occurrence occ = Assert.Single(await repo.GetOccurrencesForTaskAsync(task.Id));

        var clock = new FakeClock(wakeTime);
        var sink = new FakeNotificationSink(clock);
        var scheduler = new FakeScheduler();
        var power = new FakePowerEvents();

        // Simulate COM cold-start Toast "完成" arriving BEFORE ReminderOrchestratorCore.StartAsync() binds handler.
        await sink.Coordinator.DispatchOrEnqueueAsync("occ_done", occ.Id, isColdStart: true);

        using var orchestrator = new ReminderOrchestratorCore(
            repo, scheduler, sink, power, settings, store, clock, () => "Asia/Shanghai");
        await orchestrator.StartAsync(enableBackgroundTimers: false);

        OccurrenceWithTask? updated = await repo.GetOccurrenceWithTaskAsync(occ.Id);
        Assert.NotNull(updated);
        Assert.Equal(OccurrenceState.Done, updated!.Occurrence.State);
        // Must NOT send any missed occurrence or catch-up summary toast for the already-completed occurrence!
        Assert.Empty(sink.OccurrenceToasts);
        Assert.Empty(sink.SummaryToasts);
    }
}
