using System.Net;
using System.Text;
using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Presentation;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Sync;
using Xunit;

namespace TodoAssistant.Tests;

/// <summary>
/// Regression tests covering P0/P1/P2 audit fixes across Core domain, reconciliation,
/// sync security/atomicity, ICS export, offline NL parser, and ASR auth.
/// </summary>
public sealed class AuditFixRegressionTests : IDisposable
{
    private readonly string _tempDir;

    public AuditFixRegressionTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"ta-auditfix-{Guid.NewGuid():N}");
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
            // Ignore Windows file lock cleanup race.
        }
    }

    private async Task<(AppDatabase Db, TodoRepository Repo)> CreateNodeAsync(string name, string deviceId = "0192f0c4-0000-7000-8000-000000000010")
    {
        var db = new AppDatabase(Path.Combine(_tempDir, $"{name}.db"));
        var repo = new TodoRepository(db, new HlcClock(deviceId));
        await repo.InitializeAsync();
        return (db, repo);
    }

    // P0-5: Interval Done -> Undo -> Done on the same day must resurrect the tombstoned next occurrence instead of orphaning.
    [Fact]
    public async Task Interval_DoneUndoDoneSameDay_ResurrectsNextOccurrenceTombstone()
    {
        (_, TodoRepository repo) = await CreateNodeAsync("interval-undo");
        long t0 = new DateTimeOffset(2026, 12, 16, 9, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();

        TaskItem task = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "给绿植浇水",
            TriggerType = TriggerType.Interval,
            DueAtMs = t0,
            IntervalDays = 3,
            TimeOfDayMinutes = 9 * 60,
            Timezone = "Asia/Shanghai",
            AckMode = AckMode.Confirm
        }, nowMs: t0);

        IReadOnlyList<Occurrence> initial = await repo.GetOccurrencesForTaskAsync(task.Id, includeDeleted: false);
        Occurrence firstOcc = Assert.Single(initial);

        // 1) First Done creates next occurrence for Dec 19 09:00
        OccurrenceActionResult done1 = await repo.MarkDoneAsync(firstOcc.Id, nowMs: t0 + 10_000L);
        Assert.NotNull(done1.NextIntervalOccurrence);
        Assert.NotNull(done1.UndoToken);
        string nextOccId = done1.NextIntervalOccurrence!.Id;
        string firstNextHlc = done1.NextIntervalOccurrence.Hlc;

        // 2) Undo soft-deletes nextOccId and restores firstOcc to Pending
        await repo.UndoAsync(done1.UndoToken!, nowMs: t0 + 20_000L);
        OccurrenceWithTask? tombstoned = await repo.GetOccurrenceWithTaskAsync(nextOccId);
        Assert.NotNull(tombstoned);
        Assert.True(tombstoned!.Occurrence.Deleted);

        // 3) Second Done on same day must RESURRECT nextOccId with a strictly newer HLC
        OccurrenceActionResult done2 = await repo.MarkDoneAsync(firstOcc.Id, nowMs: t0 + 30_000L);
        Assert.NotNull(done2.NextIntervalOccurrence);
        Assert.Equal(nextOccId, done2.NextIntervalOccurrence!.Id);
        Assert.False(done2.NextIntervalOccurrence.Deleted);
        Assert.Equal(OccurrenceState.Pending, done2.NextIntervalOccurrence.State);
        Assert.True(StringComparer.Ordinal.Compare(done2.NextIntervalOccurrence.Hlc, firstNextHlc) > 0);

        OccurrenceWithTask? liveNext = await repo.GetOccurrenceWithTaskAsync(nextOccId);
        Assert.NotNull(liveNext);
        Assert.False(liveNext!.Occurrence.Deleted);
        Assert.Equal(liveNext.Occurrence.ScheduledAtMs, liveNext.Occurrence.NextFireAtMs);
    }

    // P1-1: Editing task to Interval or Timer must reconcile/retire stale occurrences cleanly.
    [Fact]
    public async Task Reconcile_EditTaskToIntervalAndTimer_RetiresStaleOccurrences()
    {
        (_, TodoRepository repo) = await CreateNodeAsync("reconcile-interval-timer");
        long t0 = new DateTimeOffset(2026, 12, 16, 10, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long dueA = t0 + 3 * 3600_000L;

        TaskItem task = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "类型转换测试",
            TriggerType = TriggerType.Once,
            DueAtMs = dueA,
            Timezone = "Asia/Shanghai",
            AckMode = AckMode.Confirm
        }, nowMs: t0);

        string onceOccId = $"{task.Id}@{dueA}";
        Assert.False((await repo.GetOccurrenceWithTaskAsync(onceOccId))!.Occurrence.Deleted);

        // Convert Once -> Interval (with new DueAtMs = dueB)
        long dueB = t0 + 48 * 3600_000L;
        task.TriggerType = TriggerType.Interval;
        task.IntervalDays = 5;
        task.DueAtMs = dueB;
        task.TimeOfDayMinutes = 10 * 60;
        await repo.UpdateTaskAsync(task, nowMs: t0 + 60_000L);

        Assert.True((await repo.GetOccurrenceWithTaskAsync(onceOccId))!.Occurrence.Deleted);
        IReadOnlyList<Occurrence> activeAfterInterval = await repo.GetOccurrencesForTaskAsync(task.Id, includeDeleted: false);
        Occurrence intervalOcc = Assert.Single(activeAfterInterval);
        Assert.Equal(dueB, intervalOcc.ScheduledAtMs);
        Assert.Equal(dueB, intervalOcc.NextFireAtMs);

        // Convert Interval -> Timer: must retire stale interval occurrence!
        task.TriggerType = TriggerType.Timer;
        task.TimerMinutes = 15;
        task.IntervalDays = null;
        task.DueAtMs = null;
        await repo.UpdateTaskAsync(task, nowMs: t0 + 120_000L);

        IReadOnlyList<Occurrence> activeAfterTimer = await repo.GetOccurrencesForTaskAsync(task.Id, includeDeleted: false);
        Assert.Empty(activeAfterTimer);
    }

    // P1-2: Deadline + AckMode.Alarm lead reminder firing during Quiet Hours must NOT defer the main dueAtMs.
    [Fact]
    public async Task ProcessFire_DeadlineAlarmLeadInQuietHours_DoesNotDeferMainDueAt()
    {
        (_, TodoRepository repo) = await CreateNodeAsync("deadline-qh-lead");
        // Deadline is Dec 17 01:30 (+08:00), lead reminder 30min before is Dec 17 01:00 (+08:00),
        // Quiet hours 23:00-07:30 (+08:00).
        long createdMs = new DateTimeOffset(2026, 12, 16, 18, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long dueMs = new DateTimeOffset(2026, 12, 17, 1, 30, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long leadMs = dueMs - 30 * 60_000L; // 01:00 (+08:00)

        TaskItem task = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "凌晨服务器割接",
            TriggerType = TriggerType.Deadline,
            DueAtMs = dueMs,
            LeadRemindersJson = "[30]",
            Timezone = "Asia/Shanghai",
            AckMode = AckMode.Alarm
        }, nowMs: createdMs);

        string occId = $"{task.Id}@{dueMs}";
        var qh = new QuietHoursPolicy(Enabled: true, StartMinutes: 23 * 60, EndMinutes: 7 * 60 + 30, AllowAlarmBypass: true);

        FireTransitionResult? res = await repo.ProcessFireAsync(occId, firedAtMs: leadMs, quietHours: qh, localTimezone: "Asia/Shanghai");
        Assert.NotNull(res);
        Assert.True(res!.IsLeadReminder);
        // Lead reminder was suppressed during quiet hours, AND main Alarm dueAtMs (01:30) MUST remain 01:30 (NOT deferred to 07:30!).
        Assert.Equal(dueMs, res.Updated.NextFireAtMs);
    }

    // P1-4: ICS export excludes CalendarMode.Off and emits RFC 5545 STATUS:CONFIRMED on VEVENT (never STATUS:COMPLETED).
    [Fact]
    public async Task ExportUpcomingIcs_ExcludesCalendarModeOff_AndUsesValidRfc5545VEventStatus()
    {
        (_, TodoRepository repo) = await CreateNodeAsync("ics-rfc");
        long nowMs = new DateTimeOffset(2026, 12, 16, 9, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long dueOff = nowMs + 2 * 3600_000L;
        long dueDone = nowMs + 3 * 3600_000L;

        await repo.CreateTaskAsync(new TaskItem
        {
            Title = "不导出到日历的私密事项",
            TriggerType = TriggerType.Once,
            DueAtMs = dueOff,
            CalendarMode = CalendarMode.Off,
            Timezone = "Asia/Shanghai"
        }, nowMs: nowMs);

        TaskItem completedTask = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "已完成会议",
            TriggerType = TriggerType.Once,
            DueAtMs = dueDone,
            CalendarMode = CalendarMode.Display,
            Timezone = "Asia/Shanghai"
        }, nowMs: nowMs);
        await repo.MarkDoneAsync($"{completedTask.Id}@{dueDone}", nowMs: nowMs + 60_000L);

        string ics = await repo.ExportUpcomingIcsAsync(daysAhead: 60, nowMs: nowMs);
        Assert.DoesNotContain("不导出到日历的私密事项", ics);
        Assert.Contains("已完成会议", ics);
        Assert.DoesNotContain("STATUS:COMPLETED", ics);
        Assert.Contains("STATUS:CONFIRMED", ics);
        Assert.Contains("X-TODOASSIST-COMPLETED:TRUE", ics);
    }

    // P1-5 & P1-10: WS replay cache rejects case-mutated signature; corrupt peer secret returns 401 cleanly.
    [Fact]
    public async Task SyncProtocolProcessor_WsReplayRejectsUpperCaseSignature_AndCorruptSecretReturns401()
    {
        var clock = new SyncCryptoVectorTests.FakeTimeProvider(DateTimeOffset.FromUnixTimeMilliseconds(1764316800000L));
        const string serverId = "0192f0c4-0000-7000-8000-0000000000aa";
        const string peerId = "0192f0c4-0000-7000-8000-0000000000bb";
        const string badPeerId = "0192f0c4-0000-7000-8000-0000000000cc";

        (AppDatabase db, TodoRepository repo) = await CreateNodeAsync("ws-replay", serverId);
        var pairing = new PairingSessionManager(clock);
        var processor = new SyncProtocolProcessor(db, repo, pairing, serverId, "WinPC", clock);

        byte[] secret = new byte[32];
        for (int i = 0; i < secret.Length; i++) secret[i] = (byte)(i + 5);
        long nowMs = clock.GetUtcNow().ToUnixTimeMilliseconds();

        await db.UpsertSyncPeerAsync(new SyncPeerRecord(
            DeviceId: peerId,
            DeviceName: "Phone",
            Platform: "android",
            SharedSecretB64: SyncCrypto.EncodeBase64Url(secret),
            PairedAtMs: nowMs,
            LastSyncAtMs: null,
            LastClientSeq: 0,
            Revoked: false));

        // First WS auth with lowercase signature succeeds
        (byte[] hmacKey, _) = SyncCrypto.DeriveKeys(secret);
        string lowerSig = SyncCrypto.Sign(hmacKey, "GET", "/api/v1/ws", peerId, nowMs, []);
        WsAuthResult first = await processor.VerifyWebSocketUpgradeAsync("/api/v1/ws", peerId, nowMs.ToString(), lowerSig);
        Assert.True(first.IsAuthenticated);

        // Replay with UPPERCASE signature must be rejected (401)
        WsAuthResult upperReplay = await processor.VerifyWebSocketUpgradeAsync("/api/v1/ws", peerId, nowMs.ToString(), lowerSig.ToUpperInvariant());
        Assert.False(upperReplay.IsAuthenticated);
        Assert.Equal(401, upperReplay.FailureStatusCode);

        // Peer with corrupted/non-decodable secret must return 401 instead of throwing unhandled exception
        await db.UpsertSyncPeerAsync(new SyncPeerRecord(
            DeviceId: badPeerId,
            DeviceName: "BrokenSecretPhone",
            Platform: "android",
            SharedSecretB64: "dpapi:!!!NOT_VALID_BASE64!!!",
            PairedAtMs: nowMs,
            LastSyncAtMs: null,
            LastClientSeq: 0,
            Revoked: false));

        WsAuthResult badWs = await processor.VerifyWebSocketUpgradeAsync("/api/v1/ws", badPeerId, nowMs.ToString(), lowerSig);
        Assert.False(badWs.IsAuthenticated);
        Assert.Equal(401, badWs.FailureStatusCode);

        SyncHttpResponse badHttp = await processor.HandlePullAsync(new SyncHttpRequest(
            Method: "POST",
            PathAndQuery: "/api/v1/sync/pull",
            DeviceIdHeader: badPeerId,
            TimestampHeader: nowMs.ToString(),
            SignatureHeader: lowerSig,
            RawBody: Encoding.UTF8.GetBytes("{}")));
        Assert.Equal(401, badHttp.StatusCode);
    }

    // P1-6: Malformed remote HLC in MergeRemoteChangesAsync must fail and roll back without committing dirty rows.
    [Fact]
    public async Task SyncMerge_MalformedRemoteHlc_RollsBackCleanly()
    {
        (_, TodoRepository repo) = await CreateNodeAsync("malformed-hlc");
        long nowMs = 1764316800000L;

        var payload = new SyncChangeset
        {
            Tasks =
            [
                new SyncTaskDto
                {
                    Id = "0192f0c4-1111-7000-8000-000000000001",
                    Title = "合法任务",
                    TriggerType = "inbox",
                    Timezone = "Asia/Shanghai",
                    AckMode = "notify",
                    NagPolicyJson = "{}",
                    CalendarMode = "off",
                    Hlc = "0001764316800000-0001-0192f0c4-0000-7000-8000-000000000099",
                    CreatedAtMs = nowMs,
                    UpdatedAtMs = nowMs
                },
                new SyncTaskDto
                {
                    Id = "0192f0c4-2222-7000-8000-000000000002",
                    Title = "畸形 HLC 任务",
                    TriggerType = "inbox",
                    Timezone = "Asia/Shanghai",
                    AckMode = "notify",
                    NagPolicyJson = "{}",
                    CalendarMode = "off",
                    Hlc = "NOT-A-VALID-HLC",
                    CreatedAtMs = nowMs,
                    UpdatedAtMs = nowMs
                }
            ]
        };

        await Assert.ThrowsAsync<FormatException>(() => repo.MergeRemoteChangesAsync(payload, nowMs: nowMs));

        // Transaction rolled back: neither the first valid row nor the malformed row was committed.
        Assert.Null(await repo.GetTaskByIdAsync("0192f0c4-1111-7000-8000-000000000001", includeDeleted: true));
        Assert.Null(await repo.GetTaskByIdAsync("0192f0c4-2222-7000-8000-000000000002", includeDeleted: true));
    }

    // P1-7: Extended reschedule NL expressions + rejecting unrecognized garbage (no silent +10m fallback).
    [Fact]
    public void OfflineNlParser_ParseRescheduleTargetMs_ParsesExtendedChineseAndRejectsGarbage()
    {
        // 2026-12-16 is Wednesday (+08:00)
        long wed10am = new DateTimeOffset(2026, 12, 16, 10, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        string tz = "Asia/Shanghai";

        long? nextMonAm = OfflineNaturalLanguageParser.ParseRescheduleTargetMs("下周一上午", wed10am, tz);
        Assert.Equal(new DateTimeOffset(2026, 12, 21, 9, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds(), nextMonAm);

        long? tomorrowPm = OfflineNaturalLanguageParser.ParseRescheduleTargetMs("明天下午", wed10am, tz);
        Assert.Equal(new DateTimeOffset(2026, 12, 17, 15, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds(), tomorrowPm);

        long? in3Days = OfflineNaturalLanguageParser.ParseRescheduleTargetMs("大后天晚上", wed10am, tz);
        Assert.Equal(new DateTimeOffset(2026, 12, 19, 20, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds(), in3Days);

        long? explicitDate = OfflineNaturalLanguageParser.ParseRescheduleTargetMs("12月25日", wed10am, tz);
        Assert.Equal(new DateTimeOffset(2026, 12, 25, 9, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds(), explicitDate);

        // Garbage text must return null instead of silently defaulting to +10m
        Assert.Null(OfflineNaturalLanguageParser.ParseRescheduleTargetMs("完全无关的乱码abc", wed10am, tz));
    }

    // P1-9: DeepSeek native ASR prefers llmApiKey over stale OpenAI asrApiKey.
    [Fact]
    public async Task AsrClient_DeepSeek_PrefersLlmApiKeyOverStaleAsrApiKey()
    {
        string? sentBearer = null;
        string? sentUrl = null;
        var handler = new StubHandler(req =>
        {
            sentBearer = req.Headers.Authorization?.Parameter;
            sentUrl = req.RequestUri?.ToString();
            return new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new StringContent("""{"text":"明天上午十点开会"}""", Encoding.UTF8, "application/json")
            };
        });

        using var http = new HttpClient(handler);
        var client = new AsrClient(http);
        var cfg = new AiRuntimeConfig(
            LlmBaseUrl: "https://api.deepseek.com/v1",
            AsrProvider: AsrProvider.DeepSeek);

        AsrTranscriptionResult res = await client.TranscribeAsync(
            wavAudioBytes: [1, 2, 3, 4],
            config: cfg,
            llmApiKey: "sk-deepseek-key",
            asrApiKey: "sk-stale-openai-key");

        Assert.Equal("https://api.deepseek.com/v1/tools/asr", sentUrl);
        Assert.Equal("sk-deepseek-key", sentBearer);
        Assert.Equal("明天上午十点开会", res.Text);
    }

    // P2-9: BatchSetArchivedAsync(archived: false) ensures initial occurrences for tasks missing them.
    [Fact]
    public async Task BatchSetArchived_Unarchive_EnsuresInitialOccurrences()
    {
        (_, TodoRepository repo) = await CreateNodeAsync("batch-unarchive");
        long nowMs = new DateTimeOffset(2026, 12, 16, 10, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long futureDue = nowMs + 5 * 3600_000L;

        TaskItem task = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "批量恢复测试",
            TriggerType = TriggerType.Once,
            DueAtMs = futureDue,
            Archived = true,
            Timezone = "Asia/Shanghai"
        }, nowMs: nowMs);

        Assert.Empty(await repo.GetOccurrencesForTaskAsync(task.Id, includeDeleted: false));

        await repo.BatchSetArchivedAsync([task.Id], archived: false, nowMs: nowMs + 60_000L);
        IReadOnlyList<Occurrence> occs = await repo.GetOccurrencesForTaskAsync(task.Id, includeDeleted: false);
        Occurrence restored = Assert.Single(occs);
        Assert.Equal(futureDue, restored.NextFireAtMs);
    }

    // P2-10: Timer + Notify + Fired aligns across AttentionRules (Notified), ReminderPresentation (Delivered), and GetTodayViewAsync (TodayActive, not dropped).
    [Fact]
    public async Task Timer_Notify_Fired_AlignedAcrossAttentionRulesPresentationAndTodayView()
    {
        (AppDatabase db, TodoRepository repo) = await CreateNodeAsync("timer-notify-fired");
        DateTimeOffset nowLocal = DateTimeOffset.Now;
        long nowMs = nowLocal.ToUnixTimeMilliseconds();
        long dueMs = nowMs - 60_000L;

        TaskItem timerTask = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "同步来源仅通知计时",
            TriggerType = TriggerType.Timer,
            TimerMinutes = 5,
            AckMode = AckMode.Notify,
            Timezone = TimeZoneHelper.GetDefaultIanaTimeZoneId()
        }, nowMs: nowMs - 600_000L);

        // Simulate legacy peer syncing a Timer+Notify occurrence in Fired state (instead of Done).
        string occId = $"{timerTask.Id}@{dueMs}";
        await db.ExecuteWriteAsync(async (conn, tx) =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = """
                INSERT INTO occurrences (id, task_id, scheduled_at_ms, state, nag_count, fired_lead_indices_json, last_fired_at_ms, updated_at_ms, hlc, deleted, local_seq)
                VALUES ($id, $tid, $due, 'fired', 1, '[]', $due, $now, '001765000000000-0001-00000000-0000-7000-8000-000000000001', 0, 999);
                """;
            cmd.Parameters.AddWithValue("$id", occId);
            cmd.Parameters.AddWithValue("$tid", timerTask.Id);
            cmd.Parameters.AddWithValue("$due", dueMs);
            cmd.Parameters.AddWithValue("$now", nowMs);
            await cmd.ExecuteNonQueryAsync();
        });

        Occurrence occ = (await repo.GetOccurrenceWithTaskAsync(occId))!.Occurrence;
        AttentionClass cls = AttentionRules.Classify(occ, timerTask, nowMs, TimeZoneHelper.GetDefaultIanaTimeZoneId());
        Assert.Equal(AttentionClass.Notified, cls);

        PresentationModel pres = ReminderPresentation.Of(occ, timerTask, nowMs, TimeZoneInfo.Local);
        Assert.Equal(PresentationKind.Delivered, pres.Kind);
        Assert.False(pres.NeedsAttention);

        TodayViewData view = await repo.GetTodayViewAsync(nowMs);
        Assert.Contains(view.TodayActive, i => i.Occurrence.Id == occId);
        Assert.DoesNotContain(view.Overdue, i => i.Occurrence.Id == occId);
    }

    // P2-16: AiOperationExecutor.ResolveTaskAsync resolves offline TaskTitleHint to the real task title.
    [Fact]
    public async Task AiOperationExecutor_ResolveTaskByTitleHint_MatchesRealTaskTitle()
    {
        (_, TodoRepository repo) = await CreateNodeAsync("ai-resolve-delete");
        long nowMs = 1764316800000L;

        TaskItem created = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "每周三晚上倒垃圾",
            TriggerType = TriggerType.Inbox,
            Timezone = "Asia/Shanghai"
        }, nowMs: nowMs);

        var executor = new AiOperationExecutor(repo);
        TaskItem? resolved = await executor.ResolveTaskAsync(taskId: null, titleHint: "倒垃圾", includeArchived: true);
        Assert.NotNull(resolved);
        Assert.Equal(created.Id, resolved!.Id);
        Assert.Equal("每周三晚上倒垃圾", resolved.Title);
    }

    private sealed class StubHandler(Func<HttpRequestMessage, HttpResponseMessage> responder) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            Task.FromResult(responder(request));
    }
}
