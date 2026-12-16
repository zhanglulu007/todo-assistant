using System.Text.Json;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class DndSummaryVectorTests
{
    private sealed record DndSummaryVectorsDoc(
        int Version,
        List<QuietHoursCase> QuietHoursCases,
        List<SuppressionCase> SuppressionCases,
        List<DigestScheduleCase> DigestScheduleCases,
        List<QuietNagDeferralCase>? QuietNagDeferralCases = null);

    private sealed record QuietNagDeferralCase(
        string Name,
        QuietHoursPolicy Policy,
        string Timezone,
        string FiredAtIso,
        string NormalNextFireIso,
        string AckMode,
        bool IsLeadReminder,
        string ExpectDeferredNextFireIso);

    private sealed record QuietHoursCase(
        string Name,
        QuietHoursPolicy Policy,
        string Timezone,
        string NowIso,
        bool ExpectInQuietHours,
        string ExpectQuietEndIso);

    private sealed record SuppressionCase(
        string Name,
        QuietHoursPolicy Policy,
        string Timezone,
        string NowIso,
        string AckMode,
        bool IsLeadReminder,
        bool ExpectSuppress);

    private sealed record DigestScheduleCase(
        string Name,
        string Timezone,
        int SummaryTimeMinutes,
        string? LastDigestDateIso,
        string NowIso,
        bool ExpectDueNow,
        string ExpectNextFireIso);

    private static readonly JsonSerializerOptions JsonOptions = new() { PropertyNameCaseInsensitive = true };

    private static DndSummaryVectorsDoc LoadDoc()
    {
        string json = File.ReadAllText(TestVectorPaths.GetVectorFilePath("dnd_summary_vectors.json"));
        return JsonSerializer.Deserialize<DndSummaryVectorsDoc>(json, JsonOptions)
            ?? throw new InvalidOperationException("Failed to load dnd_summary_vectors.json");
    }

    public static IEnumerable<object[]> QuietHoursCases() =>
        LoadDoc().QuietHoursCases.Select(c => new object[] { c.Name });

    public static IEnumerable<object[]> SuppressionCases() =>
        LoadDoc().SuppressionCases.Select(c => new object[] { c.Name });

    public static IEnumerable<object[]> DigestScheduleCases() =>
        LoadDoc().DigestScheduleCases.Select(c => new object[] { c.Name });

    [Theory]
    [MemberData(nameof(QuietHoursCases))]
    public void QuietHoursVector_MatchesInQuietHoursAndEndTime(string caseName)
    {
        QuietHoursCase c = LoadDoc().QuietHoursCases.Single(x => x.Name == caseName);
        long nowMs = TestVectorPaths.ParseIsoToUtcMs(c.NowIso);
        long expectedEndMs = TestVectorPaths.ParseIsoToUtcMs(c.ExpectQuietEndIso);

        bool actualInQuiet = QuietHoursEngine.IsInQuietHours(nowMs, c.Timezone, c.Policy);
        long actualEndMs = QuietHoursEngine.ComputeQuietHoursEndMs(nowMs, c.Timezone, c.Policy);

        Assert.Equal(c.ExpectInQuietHours, actualInQuiet);
        Assert.Equal(expectedEndMs, actualEndMs);
    }

    [Theory]
    [MemberData(nameof(SuppressionCases))]
    public void SuppressionVector_MatchesExpected(string caseName)
    {
        SuppressionCase c = LoadDoc().SuppressionCases.Single(x => x.Name == caseName);
        long nowMs = TestVectorPaths.ParseIsoToUtcMs(c.NowIso);
        AckMode ackMode = EnumWireExtensions.ParseAckMode(c.AckMode);

        bool actualSuppress = QuietHoursEngine.ShouldSuppressNotification(
            nowMs,
            c.Timezone,
            ackMode,
            c.IsLeadReminder,
            c.Policy);

        Assert.Equal(c.ExpectSuppress, actualSuppress);
    }

    [Theory]
    [MemberData(nameof(DigestScheduleCases))]
    public void DigestScheduleVector_MatchesDueNowAndNextFire(string caseName)
    {
        DigestScheduleCase c = LoadDoc().DigestScheduleCases.Single(x => x.Name == caseName);
        long nowMs = TestVectorPaths.ParseIsoToUtcMs(c.NowIso);
        long expectedNextMs = TestVectorPaths.ParseIsoToUtcMs(c.ExpectNextFireIso);

        bool actualDueNow = QuietHoursEngine.IsDigestDueNow(
            nowMs,
            c.Timezone,
            c.SummaryTimeMinutes,
            c.LastDigestDateIso);

        long actualNextMs = QuietHoursEngine.ComputeNextDigestFireMs(
            nowMs,
            c.Timezone,
            c.SummaryTimeMinutes,
            c.LastDigestDateIso);

        Assert.Equal(c.ExpectDueNow, actualDueNow);
        Assert.Equal(expectedNextMs, actualNextMs);
    }

    [Fact]
    public void FormatLocalDateIso_HonorsTargetTimezone()
    {
        // 2026-12-02 01:30 +08:00 == 2026-12-01 17:30 UTC
        long ts = TestVectorPaths.ParseIsoToUtcMs("2026-12-02T01:30:00+08:00");

        Assert.Equal("2026-12-02", QuietHoursEngine.FormatLocalDateIso(ts, "Asia/Shanghai"));
        Assert.Equal("2026-12-01", QuietHoursEngine.FormatLocalDateIso(ts, "UTC"));
    }

    [Fact]
    public void QuietNagDeferralVectors_MatchExpected()
    {
        List<QuietNagDeferralCase>? cases = LoadDoc().QuietNagDeferralCases;
        Assert.NotNull(cases);
        Assert.NotEmpty(cases!);
        foreach (QuietNagDeferralCase c in cases!)
        {
            long firedAtMs = TestVectorPaths.ParseIsoToUtcMs(c.FiredAtIso);
            long normalNextMs = TestVectorPaths.ParseIsoToUtcMs(c.NormalNextFireIso);
            long expectedMs = TestVectorPaths.ParseIsoToUtcMs(c.ExpectDeferredNextFireIso);
            long? actualMs = QuietHoursEngine.ComputeDeferredNextFireMs(
                firedAtMs,
                normalNextMs,
                c.Timezone,
                EnumWireExtensions.ParseAckMode(c.AckMode),
                c.IsLeadReminder,
                c.Policy);
            Assert.Equal(expectedMs, actualMs);
        }
    }

    [Fact]
    public async Task ProcessFireAsync_IntegratesQuietNagDeferralVectors()
    {
        List<QuietNagDeferralCase>? cases = LoadDoc().QuietNagDeferralCases;
        Assert.NotNull(cases);
        Assert.NotEmpty(cases!);

        string tempDir = Path.Combine(Path.GetTempPath(), $"TodoAssistantS02_{Guid.NewGuid():N}");
        Directory.CreateDirectory(tempDir);
        try
        {
            var db = new AppDatabase(Path.Combine(tempDir, "s02.db"));
            var repo = new TodoRepository(db, new HlcClock("0192f0c4-6f1e-7c3a-9b2d-4a5e6f708199"));
            await repo.InitializeAsync();

            foreach (QuietNagDeferralCase c in cases!)
            {
                if (c.IsLeadReminder)
                {
                    continue;
                }

                long firedAtMs = TestVectorPaths.ParseIsoToUtcMs(c.FiredAtIso);
                long normalNextMs = TestVectorPaths.ParseIsoToUtcMs(c.NormalNextFireIso);
                long expectedMs = TestVectorPaths.ParseIsoToUtcMs(c.ExpectDeferredNextFireIso);
                int intervalMinutes = Math.Max(1, (int)((normalNextMs - firedAtMs) / 60_000L));

                var task = new TaskItem
                {
                    Title = c.Name,
                    TriggerType = TriggerType.Once,
                    DueAtMs = firedAtMs,
                    Timezone = c.Timezone,
                    AckMode = EnumWireExtensions.ParseAckMode(c.AckMode)
                };
                task.SetNagPolicy(new NagPolicy(IntervalMinutes: intervalMinutes, MaxCount: 6, GraceMinutes: 120));
                await repo.CreateTaskAsync(task, nowMs: firedAtMs - 60_000L);

                string occId = $"{task.Id}@{firedAtMs}";
                FireTransitionResult? res = await repo.ProcessFireAsync(occId, firedAtMs, c.Policy, c.Timezone);
                Assert.NotNull(res);
                Assert.Equal(expectedMs, res!.Updated.NextFireAtMs);

                OccurrenceWithTask? persisted = await repo.GetOccurrenceWithTaskAsync(occId);
                Assert.Equal(expectedMs, persisted!.Occurrence.NextFireAtMs);
            }
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            try { Directory.Delete(tempDir, recursive: true); } catch (IOException) { }
        }
    }

    [Fact]
    public void SettingsStore_PersistsClampsAndNotifiesM3QuietHoursAndDigestPreferences()
    {
        string tempDir = Path.Combine(Path.GetTempPath(), $"TodoAssistantM3Settings_{Guid.NewGuid():N}");
        Directory.CreateDirectory(tempDir);
        try
        {
            var store = new SettingsStore(tempDir);
            AppSettings defaults = store.LoadOrCreate();

            Assert.False(defaults.QuietHoursEnabled);
            Assert.Equal(1380, defaults.QuietHoursStartMinutes);
            Assert.Equal(420, defaults.QuietHoursEndMinutes);
            Assert.True(defaults.QuietHoursAllowAlarmBypass);
            Assert.True(defaults.MissedSummaryEnabled);
            Assert.Equal(510, defaults.MissedSummaryTimeMinutes);
            Assert.Null(defaults.LastDigestDateIso);

            Assert.Equal(new QuietHoursPolicy(false, 1380, 420, true), defaults.GetQuietHoursPolicy());
            Assert.Equal(new MissedSummaryPolicy(true, 510), defaults.GetMissedSummaryPolicy());

            AppSettings? savedEventArg = null;
            store.SettingsSaved += (_, s) => savedEventArg = s;

            defaults.QuietHoursEnabled = true;
            defaults.QuietHoursStartMinutes = -50;
            defaults.QuietHoursEndMinutes = 2500;
            defaults.QuietHoursAllowAlarmBypass = false;
            defaults.MissedSummaryEnabled = false;
            defaults.MissedSummaryTimeMinutes = 9999;
            defaults.LastDigestDateIso = "2026-12-01";
            store.Save(defaults);

            Assert.Same(defaults, savedEventArg);

            AppSettings reloaded = store.LoadOrCreate();
            Assert.True(reloaded.QuietHoursEnabled);
            Assert.Equal(0, reloaded.QuietHoursStartMinutes);
            Assert.Equal(1439, reloaded.QuietHoursEndMinutes);
            Assert.False(reloaded.QuietHoursAllowAlarmBypass);
            Assert.False(reloaded.MissedSummaryEnabled);
            Assert.Equal(1439, reloaded.MissedSummaryTimeMinutes);
            Assert.Equal("2026-12-01", reloaded.LastDigestDateIso);
        }
        finally
        {
            try { Directory.Delete(tempDir, recursive: true); } catch (IOException) { }
        }
    }

    [Fact]
    public async Task GetMissedSummaryItemsAsync_SelectsOnlyEligibleItemsSortedAscending()
    {
        string tempDir = Path.Combine(Path.GetTempPath(), $"TodoAssistantM3Repo_{Guid.NewGuid():N}");
        Directory.CreateDirectory(tempDir);

        try
        {
            var db = new AppDatabase(Path.Combine(tempDir, "todoassistant.db"));
            var hlc = new HlcClock("0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192");
            var repo = new TodoRepository(db, hlc, new UuidV7Generator(), HolidayCalendar.Default);
            await repo.InitializeAsync();

            const string tz = "Asia/Shanghai";
            long nowMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-02T08:30:00+08:00");

            // 1. ELIGIBLE: prior-day overdue pending (scheduled Dec 1 18:00 < startOfToday Dec 2 00:00)
            long priorDayPendingMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T18:00:00+08:00");
            TaskItem priorPendingTask = await repo.CreateTaskAsync(new TaskItem
            {
                Title = "昨日未触发待办",
                TriggerType = TriggerType.Once,
                DueAtMs = priorDayPendingMs,
                Timezone = tz,
                AckMode = AckMode.Confirm
            }, nowMs: priorDayPendingMs - 60_000);
            Occurrence priorPendingOcc = (await repo.GetOccurrencesForTaskAsync(priorPendingTask.Id)).Single();

            // 2. ELIGIBLE: missed occurrence (scheduled Dec 1 20:00, transitions to missed after maxCount=1)
            long missedDueMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T20:00:00+08:00");
            TaskItem missedTask = await repo.CreateTaskAsync(new TaskItem
            {
                Title = "已错过待办",
                TriggerType = TriggerType.Once,
                DueAtMs = missedDueMs,
                Timezone = tz,
                AckMode = AckMode.Confirm,
                NagPolicyJson = new NagPolicy(IntervalMinutes: 10, MaxCount: 1, GraceMinutes: 120).ToJson()
            }, nowMs: missedDueMs - 60_000);
            Occurrence missedOcc = (await repo.GetOccurrencesForTaskAsync(missedTask.Id)).Single();
            await repo.ProcessFireAsync(missedOcc.Id, firedAtMs: missedDueMs);
            FireTransitionResult? missedRes = await repo.ProcessFireAsync(missedOcc.Id, firedAtMs: missedDueMs + 10 * 60_000L);
            Assert.Equal(OccurrenceState.Missed, missedRes!.Updated.State);

            // 3. ELIGIBLE: unconfirmed past fired occurrence (scheduled Dec 2 01:00 <= now 08:30, e.g. quiet hours suppressed)
            long firedDueMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-02T01:00:00+08:00");
            TaskItem firedTask = await repo.CreateTaskAsync(new TaskItem
            {
                Title = "夜间静默未确认待办",
                TriggerType = TriggerType.Once,
                DueAtMs = firedDueMs,
                Timezone = tz,
                AckMode = AckMode.Confirm
            }, nowMs: firedDueMs - 60_000);
            Occurrence firedOcc = (await repo.GetOccurrencesForTaskAsync(firedTask.Id)).Single();
            FireTransitionResult? firedRes = await repo.ProcessFireAsync(firedOcc.Id, firedAtMs: firedDueMs);
            Assert.Equal(OccurrenceState.Fired, firedRes!.Updated.State);

            // 4. EXCLUDED: today's pending occurrence (scheduled Dec 2 08:00 >= startOfToday Dec 2 00:00)
            long todayPendingMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-02T08:00:00+08:00");
            await repo.CreateTaskAsync(new TaskItem
            {
                Title = "今日稍早待触发",
                TriggerType = TriggerType.Once,
                DueAtMs = todayPendingMs,
                Timezone = tz
            }, nowMs: todayPendingMs - 60_000);

            // 5. EXCLUDED: future pending occurrence (scheduled Dec 2 14:00)
            long futurePendingMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-02T14:00:00+08:00");
            await repo.CreateTaskAsync(new TaskItem
            {
                Title = "未来待办",
                TriggerType = TriggerType.Once,
                DueAtMs = futurePendingMs,
                Timezone = tz
            }, nowMs: nowMs - 60_000);

            // 6. EXCLUDED: done occurrence (past)
            long doneDueMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T15:00:00+08:00");
            TaskItem doneTask = await repo.CreateTaskAsync(new TaskItem
            {
                Title = "已完成待办",
                TriggerType = TriggerType.Once,
                DueAtMs = doneDueMs,
                Timezone = tz
            }, nowMs: doneDueMs - 60_000);
            Occurrence doneOcc = (await repo.GetOccurrencesForTaskAsync(doneTask.Id)).Single();
            await repo.MarkDoneAsync(doneOcc.Id, nowMs: doneDueMs + 1000);

            // 7. EXCLUDED: skipped occurrence (past)
            long skippedDueMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T16:00:00+08:00");
            TaskItem skippedTask = await repo.CreateTaskAsync(new TaskItem
            {
                Title = "已跳过待办",
                TriggerType = TriggerType.Once,
                DueAtMs = skippedDueMs,
                Timezone = tz
            }, nowMs: skippedDueMs - 60_000);
            Occurrence skippedOcc = (await repo.GetOccurrencesForTaskAsync(skippedTask.Id)).Single();
            await repo.MarkSkippedAsync(skippedOcc.Id, nowMs: skippedDueMs + 1000);

            // 8. EXCLUDED: snoozed occurrence (originally yesterday, snoozed to later today)
            long snoozedDueMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T17:00:00+08:00");
            TaskItem snoozedTask = await repo.CreateTaskAsync(new TaskItem
            {
                Title = "已推迟待办",
                TriggerType = TriggerType.Once,
                DueAtMs = snoozedDueMs,
                Timezone = tz
            }, nowMs: snoozedDueMs - 60_000);
            Occurrence snoozedOcc = (await repo.GetOccurrencesForTaskAsync(snoozedTask.Id)).Single();
            await repo.SnoozeOccurrenceAsync(snoozedOcc.Id, nowMs + 60 * 60_000L, nowMs: snoozedDueMs + 1000, snoozeMinutes: 60);

            // 9. EXCLUDED: inbox occurrence (undated)
            await repo.CreateTaskAsync(new TaskItem
            {
                Title = "收件箱想法",
                TriggerType = TriggerType.Inbox,
                Timezone = tz
            }, nowMs: priorDayPendingMs);

            // 10. EXCLUDED: soft-deleted task with past occurrence
            long deletedDueMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T14:00:00+08:00");
            TaskItem deletedTask = await repo.CreateTaskAsync(new TaskItem
            {
                Title = "已删除待办",
                TriggerType = TriggerType.Once,
                DueAtMs = deletedDueMs,
                Timezone = tz
            }, nowMs: deletedDueMs - 60_000);
            await repo.SoftDeleteTaskAsync(deletedTask.Id, nowMs: nowMs - 1000);

            // 11. EXCLUDED: archived task with past occurrence
            long archivedDueMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T13:00:00+08:00");
            TaskItem archivedTask = await repo.CreateTaskAsync(new TaskItem
            {
                Title = "已归档待办",
                TriggerType = TriggerType.Once,
                DueAtMs = archivedDueMs,
                Timezone = tz
            }, nowMs: archivedDueMs - 60_000);
            await repo.SetTaskArchivedAsync(archivedTask.Id, archived: true, nowMs: nowMs - 1000);

            IReadOnlyList<OccurrenceWithTask> results = await repo.GetMissedSummaryItemsAsync(nowMs, tz);

            Assert.Equal(3, results.Count);
            Assert.Equal(
                [priorPendingOcc.Id, missedOcc.Id, firedOcc.Id],
                results.Select(r => r.Occurrence.Id).ToArray());
            Assert.Equal(
                ["昨日未触发待办", "已错过待办", "夜间静默未确认待办"],
                results.Select(r => r.Task.Title).ToArray());
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            try { Directory.Delete(tempDir, recursive: true); } catch (IOException) { }
        }
    }
}
