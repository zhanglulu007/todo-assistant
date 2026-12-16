using System.Xml.Linq;
using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using TodoAssistant.Presentation;
using Xunit;

namespace TodoAssistant.Presentation.Tests;

public sealed class M4PresentationTests : IDisposable
{
    private readonly string _tempDir;

    public M4PresentationTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"todoassistant-m4-pres-{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        try
        {
            SqliteConnection.ClearAllPools();
            if (Directory.Exists(_tempDir))
            {
                Directory.Delete(_tempDir, recursive: true);
            }
        }
        catch { }
    }

    // =========================================================================
    // F-10 / N-11 / F-30 / F-32: ToastPayloadBuilder Type-Differentiated XML
    // =========================================================================

    [Fact]
    public void ToastPayloadBuilder_BuildsValidTypeDifferentiatedXmlForAllModesAndPrivacy()
    {
        string tz = "Asia/Shanghai";
        long nowMs = new DateTimeOffset(2026, 12, 16, 14, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        var occ = new Occurrence { Id = "occ-1", TaskId = "task-1", ScheduledAtMs = nowMs };

        // 1) Alarm: scenario=alarm, looping Alarm3 audio, Done/10m/Tonight + contextMenu Skip
        var alarmTask = new TaskItem { Id = "task-1", Title = "吃药提醒", Notes = "饭后服用", TriggerType = TriggerType.Once, AckMode = AckMode.Alarm };
        string alarmXml = ToastPayloadBuilder.BuildOccurrenceToastXml(
            occ, alarmTask, isLeadReminder: false, subtitle: "强提醒", notesPreview: "饭后服用",
            silent: false, alarmLoopSound: "Alarm3", privacyHideTitle: false, nowMs: nowMs, timezone: tz);
        XDocument alarmDoc = XDocument.Parse(alarmXml);
        Assert.Equal("alarm", alarmDoc.Root?.Attribute("scenario")?.Value);
        Assert.Equal("ms-winsoundevent:Notification.Looping.Alarm3", alarmDoc.Descendants("audio").Single().Attribute("src")?.Value);
        Assert.Equal("true", alarmDoc.Descendants("audio").Single().Attribute("loop")?.Value);
        string[] alarmArgs = alarmDoc.Descendants("action").Select(a => a.Attribute("arguments")?.Value ?? "").ToArray();
        Assert.Contains(alarmArgs, a => a.Contains("action=occ_done"));
        Assert.Contains(alarmArgs, a => a.Contains("action=occ_snooze10"));
        Assert.Contains(alarmArgs, a => a.Contains("action=occ_snooze_tonight"));
        Assert.Contains(alarmArgs, a => a.Contains("action=occ_skip"));

        // 2) Notify: Done + 1 hour snooze + contextMenu Skip
        var notifyTask = new TaskItem { Id = "task-2", Title = "回复邮件", TriggerType = TriggerType.Once, AckMode = AckMode.Notify };
        string notifyXml = ToastPayloadBuilder.BuildOccurrenceToastXml(
            occ, notifyTask, isLeadReminder: false, subtitle: "提醒", notesPreview: null,
            silent: false, alarmLoopSound: "Alarm", privacyHideTitle: false, nowMs: nowMs, timezone: tz);
        XDocument notifyDoc = XDocument.Parse(notifyXml);
        string[] notifyArgs = notifyDoc.Descendants("action").Select(a => a.Attribute("arguments")?.Value ?? "").ToArray();
        Assert.Contains(notifyArgs, a => a.Contains("action=occ_done"));
        Assert.Contains(notifyArgs, a => a.Contains("action=occ_snooze60"));
        Assert.DoesNotContain(notifyArgs, a => a.Contains("action=occ_snooze10"));

        // 3) Timer (N-11): Done + +5m + +10m extend buttons
        var timerTask = new TaskItem { Id = "task-3", Title = "泡茶", TriggerType = TriggerType.Timer, TimerMinutes = 5, AckMode = AckMode.Confirm };
        string timerXml = ToastPayloadBuilder.BuildOccurrenceToastXml(
            occ, timerTask, isLeadReminder: false, subtitle: "计时结束", notesPreview: null,
            silent: false, alarmLoopSound: "Alarm", privacyHideTitle: false, nowMs: nowMs, timezone: tz);
        XDocument timerDoc = XDocument.Parse(timerXml);
        string[] timerArgs = timerDoc.Descendants("action").Select(a => a.Attribute("arguments")?.Value ?? "").ToArray();
        Assert.Contains(timerArgs, a => a.Contains("action=occ_done"));
        Assert.Contains(timerArgs, a => a.Contains("action=occ_extend5"));
        Assert.Contains(timerArgs, a => a.Contains("action=occ_extend10"));

        // 4) Lead reminder: 知道了 + 已完成, no alarm looping audio
        string leadXml = ToastPayloadBuilder.BuildOccurrenceToastXml(
            occ, alarmTask, isLeadReminder: true, subtitle: "提前提醒", notesPreview: null,
            silent: false, alarmLoopSound: "Alarm3", privacyHideTitle: false, nowMs: nowMs, timezone: tz);
        XDocument leadDoc = XDocument.Parse(leadXml);
        string[] leadArgs = leadDoc.Descendants("action").Select(a => a.Attribute("arguments")?.Value ?? "").ToArray();
        Assert.Contains(leadArgs, a => a.Contains("action=occ_ack"));
        Assert.Contains(leadArgs, a => a.Contains("action=occ_done"));
        Assert.Empty(leadDoc.Descendants("audio"));

        // 5) Privacy mode (F-32) + Silent quiet-hours override
        string privXml = ToastPayloadBuilder.BuildOccurrenceToastXml(
            occ, alarmTask, isLeadReminder: false, subtitle: "强提醒", notesPreview: "绝密病历信息",
            silent: true, alarmLoopSound: "Alarm3", privacyHideTitle: true, nowMs: nowMs, timezone: tz);
        XDocument privDoc = XDocument.Parse(privXml);
        Assert.DoesNotContain("吃药提醒", privXml);
        Assert.DoesNotContain("绝密病历信息", privXml);
        Assert.Contains("待办助手提醒", privXml);
        Assert.Contains("有 1 条待办提醒", privXml);
        Assert.Equal("true", privDoc.Descendants("audio").Single().Attribute("silent")?.Value);
    }

    // =========================================================================
    // F-10 / N-11: ReminderOrchestratorCore New Toast Actions
    // =========================================================================

    [Fact]
    public async Task Orchestrator_HandlesExtendTimerSnoozeTonightAndSkipActions()
    {
        var store = new SettingsStore(_tempDir);
        AppSettings settings = store.LoadOrCreate();
        var db = new AppDatabase(AppPaths.GetDatabasePath(_tempDir));
        var repo = new TodoRepository(db, new HlcClock(settings.DeviceId));
        await repo.InitializeAsync();

        DateTimeOffset now = new(2026, 12, 16, 14, 0, 0, TimeSpan.FromHours(8));
        long nowMs = now.ToUnixTimeMilliseconds();
        var clock = new FakeClock(now);
        var sink = new FakeNotificationSink(clock);
        var scheduler = new FakeScheduler();
        var power = new FakePowerEvents();

        using var orchestrator = new ReminderOrchestratorCore(
            repo, scheduler, sink, power, settings, store, clock, () => "Asia/Shanghai");
        await orchestrator.StartAsync(enableBackgroundTimers: false);

        // 1) Timer +5min extend (occ_extend5)
        TaskItem timerTask = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "番茄钟",
            TriggerType = TriggerType.Timer,
            TimerMinutes = 25,
            AckMode = AckMode.Confirm,
            Timezone = "Asia/Shanghai"
        }, nowMs: nowMs);
        Occurrence timerOcc = await repo.StartTimerAsync(timerTask.Id, nowMs);
        long originalEnd = timerOcc.ScheduledAtMs!.Value;

        await sink.Coordinator.DispatchOrEnqueueAsync("occ_extend5", timerOcc.Id, isColdStart: true);
        OccurrenceWithTask? extended = await repo.GetOccurrenceWithTaskAsync(timerOcc.Id);
        Assert.NotNull(extended);
        Assert.True((extended!.Occurrence.SnoozeUntilMs ?? extended.Occurrence.ScheduledAtMs) >= originalEnd + 5 * 60_000L);
        Assert.Contains(sink.ConfirmationToasts, c => c.Title.Contains("已延长计时") && c.Body.Contains("已延长 5 分钟"));

        // 2) Snooze tonight (occ_snooze_tonight)
        TaskItem onceTask = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "整理发票",
            TriggerType = TriggerType.Once,
            DueAtMs = nowMs + 60_000L,
            AckMode = AckMode.Confirm,
            Timezone = "Asia/Shanghai"
        }, nowMs: nowMs);
        string onceOccId = $"{onceTask.Id}@{onceTask.DueAtMs}";
        await sink.Coordinator.DispatchOrEnqueueAsync("occ_snooze_tonight", onceOccId, isColdStart: false);
        OccurrenceWithTask? snoozed = await repo.GetOccurrenceWithTaskAsync(onceOccId);
        Assert.Equal(OccurrenceState.Snoozed, snoozed!.Occurrence.State);
        Assert.Equal(ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, "Asia/Shanghai"), snoozed.Occurrence.SnoozeUntilMs);

        // 3) Skip occurrence (occ_skip)
        TaskItem skipTask = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "今日晨跑",
            TriggerType = TriggerType.Once,
            DueAtMs = nowMs + 120_000L,
            AckMode = AckMode.Notify,
            Timezone = "Asia/Shanghai"
        }, nowMs: nowMs);
        string skipOccId = $"{skipTask.Id}@{skipTask.DueAtMs}";
        await sink.Coordinator.DispatchOrEnqueueAsync("occ_skip", skipOccId, isColdStart: true);
        OccurrenceWithTask? skipped = await repo.GetOccurrenceWithTaskAsync(skipOccId);
        Assert.Equal(OccurrenceState.Skipped, skipped!.Occurrence.State);
        Assert.Contains(sink.ConfirmationToasts, c => c.Title.Contains("已跳过待办") && c.Body.Contains("今日晨跑"));
    }

    // =========================================================================
    // F-17: UpdateVersionComparer SemVer & GitHub Releases JSON Parsing
    // =========================================================================

    [Fact]
    public void UpdateVersionComparer_ComparesSemVerAndParsesGitHubReleaseSafely()
    {
        Assert.True(UpdateVersionComparer.IsNewerVersion("1.5.3", "v1.5.4"));
        Assert.True(UpdateVersionComparer.IsNewerVersion("1.5.4-rc1", "v1.5.4"));
        Assert.True(UpdateVersionComparer.IsNewerVersion("1.5.4", "2.0.0"));
        Assert.False(UpdateVersionComparer.IsNewerVersion("1.5.4", "v1.5.4"));
        Assert.False(UpdateVersionComparer.IsNewerVersion("1.5.4", "v1.5.3"));
        Assert.False(UpdateVersionComparer.IsNewerVersion("1.5.4", "v1.5.4-beta1"));
        Assert.False(UpdateVersionComparer.IsNewerVersion("1.5.4", "not-a-version"));

        string validJson = """
            {
              "tag_name": "v1.5.4",
              "name": "v1.5.4 功能补齐",
              "html_url": "https://github.com/zhanglulu007/todo-assistant/releases/tag/v1.5.4",
              "body": "新增计划页四分段、改期浮层、批量操作与备份恢复。",
              "draft": false,
              "prerelease": false,
              "published_at": "2026-12-16T10:00:00Z"
            }
            """;
        Assert.True(UpdateVersionComparer.TryParseGitHubReleaseJson(validJson, out LatestReleaseInfo? info));
        Assert.NotNull(info);
        Assert.Equal("v1.5.4", info!.TagName);
        Assert.Contains("github.com", info.HtmlUrl);

        // Rejects draft, prerelease, and non-HTTPS URLs
        Assert.False(UpdateVersionComparer.TryParseGitHubReleaseJson(
            """{"tag_name":"v1.5.5","html_url":"https://github.com/x","draft":true,"prerelease":false}""", out _));
        Assert.False(UpdateVersionComparer.TryParseGitHubReleaseJson(
            """{"tag_name":"v1.5.5-rc1","html_url":"https://github.com/x","draft":false,"prerelease":true}""", out _));
        Assert.False(UpdateVersionComparer.TryParseGitHubReleaseJson(
            """{"tag_name":"v1.5.5","html_url":"http://insecure.example.com/dl","draft":false,"prerelease":false}""", out _));
    }
}
