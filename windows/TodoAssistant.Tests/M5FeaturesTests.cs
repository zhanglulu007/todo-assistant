using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Export;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using Xunit;

namespace TodoAssistant.Tests;

/// <summary>
/// M5 (F-16 / F-19): Unit tests for RFC 5545 ICS calendar export (60-day read-only horizon)
/// and completion statistics / 30-day trend calculations.
/// </summary>
public sealed class M5FeaturesTests : IDisposable
{
    private readonly string _tempDir;
    private readonly AppDatabase _db;
    private readonly TodoRepository _repo;

    public M5FeaturesTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"todoassist-m5-{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
        _db = new AppDatabase(Path.Combine(_tempDir, "m5-test.db"));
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
    public async Task ExportUpcomingIcs_Covers60DayHorizonWithoutMutatingDbAndFormatsRfc5545()
    {
        await _repo.InitializeAsync();
        long nowMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T09:00:00+08:00");
        long deadlineDue = TestVectorPaths.ParseIsoToUtcMs("2026-12-10T18:00:00+08:00");
        long rruleStart = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T10:00:00+08:00");

        TagItem workTag = await _repo.CreateOrGetTagAsync("工作", nowMs: nowMs);

        TaskItem deadlineTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "提交项目总结, 含分号;与反斜杠\\",
            Notes = "第一行\n第二行",
            TriggerType = TriggerType.Deadline,
            DueAtMs = deadlineDue,
            LeadRemindersJson = "[1440,120]",
            Timezone = "Asia/Shanghai",
            AckMode = AckMode.Confirm
        }, tagIds: [workTag.Id], nowMs: nowMs);

        await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "每月十号还款",
            TriggerType = TriggerType.RRule,
            DueAtMs = rruleStart,
            RRule = "FREQ=MONTHLY;BYMONTHDAY=10",
            Timezone = "Asia/Shanghai",
            AckMode = AckMode.Confirm
        }, nowMs: nowMs);

        // Inbox & Timer tasks MUST be excluded from ICS
        await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "收件箱灵感",
            TriggerType = TriggerType.Inbox,
            Timezone = "Asia/Shanghai"
        }, nowMs: nowMs);

        (long seqBefore, string digestBefore) = await _repo.ComputeDigestAsync();
        string ics = await _repo.ExportUpcomingIcsAsync(daysAhead: 60, nowMs: nowMs);
        (long seqAfter, string digestAfter) = await _repo.ComputeDigestAsync();

        // Strictly read-only: zero DB mutation
        Assert.Equal(seqBefore, seqAfter);
        Assert.Equal(digestBefore, digestAfter);

        Assert.StartsWith("BEGIN:VCALENDAR\r\n", ics);
        Assert.EndsWith("END:VCALENDAR\r\n", ics);
        Assert.Contains("SUMMARY:提交项目总结\\, 含分号\\;与反斜杠\\\\", ics);
        Assert.Contains("DESCRIPTION:第一行\\n第二行", ics);
        Assert.Contains("CATEGORIES:工作", ics);
        Assert.Contains("TRIGGER:-PT1440M", ics);
        Assert.Contains("TRIGGER:-PT120M", ics);
        Assert.DoesNotContain("收件箱灵感", ics);

        // Monthly recurring task within 60 days from 2026-12-01 MUST include BOTH 2026-12-10 AND 2027-01-10
        Assert.Contains("DTSTART:20261210T020000Z", ics);
        Assert.Contains("DTSTART:20270110T020000Z", ics);

        // Verify RFC 5545 75-octet folding invariant on every physical line
        string[] lines = ics.Split("\r\n", StringSplitOptions.RemoveEmptyEntries);
        foreach (string line in lines)
        {
            int octets = System.Text.Encoding.UTF8.GetByteCount(line);
            Assert.True(octets <= 75, $"ICS line exceeded 75 UTF-8 octets ({octets}): {line}");
        }

        _ = deadlineTask;
    }

    [Fact]
    public async Task GetCompletionStats_ComputesWeekCountStreakOnTimeRateAnd30DayBuckets()
    {
        await _repo.InitializeAsync();
        TimeZoneInfo localTz = TimeZoneInfo.Local;
        DateOnly today = new(2026, 12, 16); // Wednesday
        long nowMs = TimeZoneHelper.LocalDateTimeToUtcMs(today, 18 * 60, localTz);

        // Day 0 (today Wed Dec 16): 2 tasks completed on time
        for (int i = 0; i < 2; i++)
        {
            long due = TimeZoneHelper.LocalDateTimeToUtcMs(today, (10 + i) * 60, localTz);
            TaskItem t = await _repo.CreateTaskAsync(new TaskItem
            {
                Title = $"今日任务{i}",
                TriggerType = TriggerType.Once,
                DueAtMs = due,
                Timezone = TimeZoneHelper.GetDefaultIanaTimeZoneId()
            }, nowMs: due - 3600_000L);
            Occurrence occ = Assert.Single(await _repo.GetOccurrencesForTaskAsync(t.Id));
            await _repo.MarkDoneAsync(occ.Id, nowMs: due + 10 * 60_000L); // same day -> on time
        }

        // Day -1 (Tue Dec 15): 1 task scheduled Dec 13, completed Dec 15 -> late
        long dueLate = TimeZoneHelper.LocalDateTimeToUtcMs(today.AddDays(-3), 10 * 60, localTz);
        long doneTue = TimeZoneHelper.LocalDateTimeToUtcMs(today.AddDays(-1), 11 * 60, localTz);
        TaskItem lateTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "迟交任务",
            TriggerType = TriggerType.Once,
            DueAtMs = dueLate,
            Timezone = TimeZoneHelper.GetDefaultIanaTimeZoneId()
        }, nowMs: dueLate - 3600_000L);
        Occurrence lateOcc = Assert.Single(await _repo.GetOccurrencesForTaskAsync(lateTask.Id));
        await _repo.MarkDoneAsync(lateOcc.Id, nowMs: doneTue);

        // Day -2 (Mon Dec 14): 1 inbox task completed on Monday (no scheduledAt -> excluded from on-time denominator)
        long doneMon = TimeZoneHelper.LocalDateTimeToUtcMs(today.AddDays(-2), 14 * 60, localTz);
        TaskItem inboxTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "灵感整理",
            TriggerType = TriggerType.Inbox,
            Timezone = TimeZoneHelper.GetDefaultIanaTimeZoneId()
        }, nowMs: doneMon - 3600_000L);
        Occurrence inboxOcc = Assert.Single(await _repo.GetOccurrencesForTaskAsync(inboxTask.Id));
        await _repo.MarkDoneAsync(inboxOcc.Id, nowMs: doneMon);

        // Day -5 (Fri Dec 11, previous week, leaves a gap on Dec 12-13 -> streak must be 3 days: Mon/Tue/Wed)
        long duePrevWeek = TimeZoneHelper.LocalDateTimeToUtcMs(today.AddDays(-5), 9 * 60, localTz);
        TaskItem prevWeekTask = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "上周任务",
            TriggerType = TriggerType.Once,
            DueAtMs = duePrevWeek,
            Timezone = TimeZoneHelper.GetDefaultIanaTimeZoneId()
        }, nowMs: duePrevWeek - 3600_000L);
        Occurrence prevOcc = Assert.Single(await _repo.GetOccurrencesForTaskAsync(prevWeekTask.Id));
        await _repo.MarkDoneAsync(prevOcc.Id, nowMs: duePrevWeek + 5 * 60_000L); // on time

        CompletionStatsSummary stats = await _repo.GetCompletionStatsAsync(days: 30, nowMs: nowMs);

        Assert.Equal(4, stats.WeekCompletedCount); // Mon(1) + Tue(1) + Wed(2)
        Assert.Equal(3, stats.CurrentStreakDays);  // Wed, Tue, Mon consecutive
        Assert.Equal(5, stats.ThirtyDayCompletedCount);
        Assert.Equal(4, stats.ScheduledEvaluatedCount); // 4 timed tasks (inbox excluded)
        Assert.Equal(3, stats.OnTimeCompletedCount);    // 2 today + 1 prev week
        Assert.Equal(75.0, stats.OnTimeRatePercent);
        Assert.Equal(30, stats.DailyBuckets.Count);
        Assert.Equal(2, stats.DailyBuckets[^1].CompletedCount); // today
        Assert.Equal(1, stats.DailyBuckets[^2].CompletedCount); // yesterday
        Assert.Equal(1, stats.DailyBuckets[^3].CompletedCount); // Mon
        Assert.Equal(0, stats.DailyBuckets[^4].CompletedCount); // Sun gap
    }
}
