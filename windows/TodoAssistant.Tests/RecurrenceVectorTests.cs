using System.Text.Json;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class RecurrenceVectorTests
{
    private sealed record RecurrenceVectorsDoc(
        int Version,
        List<OccurrenceIdCase> OccurrenceIdCases,
        List<ExpandCase> ExpandCases,
        List<IntervalNextCase> IntervalNextCases,
        List<DeadlineLeadCase> DeadlineLeadCases);

    private sealed record OccurrenceIdCase(
        string Name,
        string TaskId,
        string TriggerType,
        string? ScheduledAtIso,
        string ExpectedId);

    private sealed record ExpandTaskDto(
        string TriggerType,
        string? DueAtIso,
        string? RRule,
        int? TimerMinutes,
        int? LunarMonth,
        int? LunarDay,
        bool? LunarIsLeap,
        int? TimeOfDayMinutes,
        string Timezone);

    private sealed record ExpandCase(
        string Name,
        ExpandTaskDto Task,
        string WindowStartIso,
        string WindowEndIso,
        List<string> ExpectedIso);

    private sealed record IntervalNextCase(
        string Name,
        int IntervalDays,
        int TimeOfDayMinutes,
        string Timezone,
        string CompletedAtIso,
        string ExpectedNextIso);

    private sealed record DeadlineLeadCase(
        string Name,
        string DueAtIso,
        List<int> LeadRemindersMinutes,
        List<string> ExpectedFireIso);

    private static readonly JsonSerializerOptions JsonOptions = new() { PropertyNameCaseInsensitive = true };

    private static RecurrenceVectorsDoc LoadDoc()
    {
        string json = File.ReadAllText(TestVectorPaths.GetVectorFilePath("recurrence_vectors.json"));
        return JsonSerializer.Deserialize<RecurrenceVectorsDoc>(json, JsonOptions)
            ?? throw new InvalidOperationException("Failed to load recurrence_vectors.json");
    }

    public static IEnumerable<object[]> OccurrenceIdCases() =>
        LoadDoc().OccurrenceIdCases.Select(c => new object[] { c.Name });

    public static IEnumerable<object[]> ExpandCases() =>
        LoadDoc().ExpandCases.Select(c => new object[] { c.Name });

    public static IEnumerable<object[]> IntervalNextCases() =>
        LoadDoc().IntervalNextCases.Select(c => new object[] { c.Name });

    public static IEnumerable<object[]> DeadlineLeadCases() =>
        LoadDoc().DeadlineLeadCases.Select(c => new object[] { c.Name });

    [Theory]
    [MemberData(nameof(OccurrenceIdCases))]
    public void OccurrenceIdVector_MatchesExpected(string caseName)
    {
        OccurrenceIdCase c = LoadDoc().OccurrenceIdCases.Single(x => x.Name == caseName);
        TriggerType trigger = EnumWireExtensions.ParseTriggerType(c.TriggerType);
        long? scheduledMs = TestVectorPaths.ParseNullableIsoToUtcMs(c.ScheduledAtIso);

        string actual = RecurrenceEngine.MakeOccurrenceId(c.TaskId, trigger, scheduledMs);
        Assert.Equal(c.ExpectedId, actual);
    }

    [Theory]
    [MemberData(nameof(ExpandCases))]
    public void ExpandVector_MatchesExpectedTimestamps(string caseName)
    {
        ExpandCase c = LoadDoc().ExpandCases.Single(x => x.Name == caseName);

        var task = new TaskItem
        {
            Id = "test-task",
            Title = c.Name,
            TriggerType = EnumWireExtensions.ParseTriggerType(c.Task.TriggerType),
            DueAtMs = TestVectorPaths.ParseNullableIsoToUtcMs(c.Task.DueAtIso),
            RRule = c.Task.RRule,
            TimerMinutes = c.Task.TimerMinutes,
            LunarMonth = c.Task.LunarMonth,
            LunarDay = c.Task.LunarDay,
            LunarIsLeap = c.Task.LunarIsLeap ?? false,
            TimeOfDayMinutes = c.Task.TimeOfDayMinutes,
            Timezone = c.Task.Timezone
        };

        long windowStart = TestVectorPaths.ParseIsoToUtcMs(c.WindowStartIso);
        long windowEnd = TestVectorPaths.ParseIsoToUtcMs(c.WindowEndIso);
        long[] expected = c.ExpectedIso.Select(TestVectorPaths.ParseIsoToUtcMs).ToArray();

        IReadOnlyList<long> actual = RecurrenceEngine.Expand(task, windowStart, windowEnd, HolidayCalendar.Default);
        Assert.Equal(expected, actual);
    }

    [Theory]
    [MemberData(nameof(IntervalNextCases))]
    public void IntervalNextVector_MatchesExpected(string caseName)
    {
        IntervalNextCase c = LoadDoc().IntervalNextCases.Single(x => x.Name == caseName);
        long completedMs = TestVectorPaths.ParseIsoToUtcMs(c.CompletedAtIso);
        long expectedMs = TestVectorPaths.ParseIsoToUtcMs(c.ExpectedNextIso);

        long actualMs = RecurrenceEngine.ComputeNextIntervalMs(c.IntervalDays, c.TimeOfDayMinutes, c.Timezone, completedMs);
        Assert.Equal(expectedMs, actualMs);
    }

    [Theory]
    [MemberData(nameof(DeadlineLeadCases))]
    public void DeadlineLeadVector_MatchesExpected(string caseName)
    {
        DeadlineLeadCase c = LoadDoc().DeadlineLeadCases.Single(x => x.Name == caseName);
        long dueMs = TestVectorPaths.ParseIsoToUtcMs(c.DueAtIso);
        long[] expected = c.ExpectedFireIso.Select(TestVectorPaths.ParseIsoToUtcMs).ToArray();

        IReadOnlyList<long> actual = RecurrenceEngine.ComputeDeadlineFireTimes(dueMs, c.LeadRemindersMinutes);
        Assert.Equal(expected, actual);
    }

    [Fact]
    public void RRule_ExtendedParts_ByMonthDayNegativeOne_AndOrdinalByDay_AndUntil_AndYearly()
    {
        // Last day of month: Jan 31, Feb 28 (2027 is non-leap), Mar 31
        var lastDayTask = new TaskItem
        {
            Id = "last-day",
            Title = "月末总结",
            TriggerType = TriggerType.RRule,
            DueAtMs = TestVectorPaths.ParseIsoToUtcMs("2027-01-31T18:00:00+08:00"),
            RRule = "FREQ=MONTHLY;BYMONTHDAY=-1;COUNT=3",
            Timezone = "Asia/Shanghai"
        };
        IReadOnlyList<long> lastDays = RecurrenceEngine.Expand(
            lastDayTask,
            TestVectorPaths.ParseIsoToUtcMs("2027-01-01T00:00:00+08:00"),
            TestVectorPaths.ParseIsoToUtcMs("2027-04-30T23:59:59+08:00"));
        Assert.Equal(
            [
                TestVectorPaths.ParseIsoToUtcMs("2027-01-31T18:00:00+08:00"),
                TestVectorPaths.ParseIsoToUtcMs("2027-02-28T18:00:00+08:00"),
                TestVectorPaths.ParseIsoToUtcMs("2027-03-31T18:00:00+08:00")
            ],
            lastDays);

        // First Monday and last Friday of month
        var ordinalTask = new TaskItem
        {
            Id = "ordinal",
            Title = "每月第一个周一",
            TriggerType = TriggerType.RRule,
            DueAtMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-07T09:00:00+08:00"),
            RRule = "FREQ=MONTHLY;BYDAY=1MO;UNTIL=20270210T235959Z",
            Timezone = "Asia/Shanghai"
        };
        IReadOnlyList<long> ordinals = RecurrenceEngine.Expand(
            ordinalTask,
            TestVectorPaths.ParseIsoToUtcMs("2026-12-01T00:00:00+08:00"),
            TestVectorPaths.ParseIsoToUtcMs("2027-04-01T00:00:00+08:00"));
        Assert.Equal(
            [
                TestVectorPaths.ParseIsoToUtcMs("2026-12-07T09:00:00+08:00"),
                TestVectorPaths.ParseIsoToUtcMs("2027-01-04T09:00:00+08:00"),
                TestVectorPaths.ParseIsoToUtcMs("2027-02-01T09:00:00+08:00")
            ],
            ordinals);

        // E-02: Yearly recurrence with BYMONTH + BYMONTHDAY + COUNT
        var yearlyTask = new TaskItem
        {
            Id = "yearly",
            Title = "年度体检",
            TriggerType = TriggerType.RRule,
            DueAtMs = TestVectorPaths.ParseIsoToUtcMs("2026-06-15T09:30:00+08:00"),
            RRule = "FREQ=YEARLY;BYMONTH=6;BYMONTHDAY=15;COUNT=3",
            Timezone = "Asia/Shanghai"
        };
        IReadOnlyList<long> yearly = RecurrenceEngine.Expand(
            yearlyTask,
            TestVectorPaths.ParseIsoToUtcMs("2026-01-01T00:00:00+08:00"),
            TestVectorPaths.ParseIsoToUtcMs("2029-12-31T23:59:59+08:00"));
        Assert.Equal(
            [
                TestVectorPaths.ParseIsoToUtcMs("2026-06-15T09:30:00+08:00"),
                TestVectorPaths.ParseIsoToUtcMs("2027-06-15T09:30:00+08:00"),
                TestVectorPaths.ParseIsoToUtcMs("2028-06-15T09:30:00+08:00")
            ],
            yearly);
    }

    [Fact]
    public void TimerDueMs_TruncatesSubSecondMilliseconds()
    {
        long startedAtMs = 1796086800789L; // .789s
        long dueMs = RecurrenceEngine.ComputeTimerDueMs(startedAtMs, 45);
        Assert.Equal(1796086800000L + 45 * 60_000L, dueMs);
        Assert.Equal(0, dueMs % 1000);
    }
}
