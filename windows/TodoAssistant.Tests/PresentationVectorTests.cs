using System.Text.Json;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Presentation;
using TodoAssistant.Core.Recurrence;
using Xunit;

namespace TodoAssistant.Tests;

/// <summary>
/// E-02a: Validates all 42 golden cases in <c>spec/vectors/presentation_vectors.json</c>
/// (completing 9/9 shared cross-platform golden vector coverage on Windows) plus
/// cross-surface <c>IndicatorAccent</c> invariants (V2-16).
/// </summary>
public sealed class PresentationVectorTests
{
    private sealed record PresentationVectorsDoc(
        int Version,
        string Timezone,
        List<PresentationCase> Cases);

    private sealed record PresentationCase(
        string Name,
        string Title,
        string TriggerType,
        string AckMode,
        int? TimerMinutes,
        string State,
        int NagCount,
        int? NagMaxCount,
        bool IsLeadReminder,
        int? FiredLeadMinutes,
        string? ScheduledAtIso,
        string? SnoozeUntilIso,
        string? NextFireAtIso,
        string? CompletedAtIso,
        string? TimerStartedAtIso,
        string NowIso,
        string ExpectKind,
        string ExpectTitle,
        List<string>? ExpectSubtitleContains,
        string ExpectAccent,
        bool? ExpectChronoCountDown,
        List<string>? ExpectActions,
        string? ExpectThirdActionLabel,
        bool? ExpectIsPriorDayDelivered,
        bool? ExpectNeedsAttention,
        float? ExpectMinProgress,
        float? ExpectMaxProgress);

    private static readonly JsonSerializerOptions JsonOptions = new() { PropertyNameCaseInsensitive = true };

    private static PresentationVectorsDoc LoadDoc()
    {
        string json = File.ReadAllText(TestVectorPaths.GetVectorFilePath("presentation_vectors.json"));
        return JsonSerializer.Deserialize<PresentationVectorsDoc>(json, JsonOptions)
            ?? throw new InvalidOperationException("Failed to load presentation_vectors.json");
    }

    public static IEnumerable<object[]> VectorCases() =>
        LoadDoc().Cases.Select(c => new object[] { c.Name });

    [Theory]
    [MemberData(nameof(VectorCases))]
    public void PresentationVector_MatchesExpected(string caseName)
    {
        PresentationVectorsDoc doc = LoadDoc();
        PresentationCase c = doc.Cases.Single(x => x.Name == caseName);
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(doc.Timezone);

        TriggerType triggerType = EnumWireExtensions.ParseTriggerType(c.TriggerType);
        AckMode ackMode = EnumWireExtensions.ParseAckMode(c.AckMode);
        OccurrenceState state = EnumWireExtensions.ParseOccurrenceState(c.State);
        long? scheduledMs = TestVectorPaths.ParseNullableIsoToUtcMs(c.ScheduledAtIso);

        var task = new TaskItem
        {
            Id = $"task-{c.Name}",
            Title = c.Title,
            TriggerType = triggerType,
            TimerMinutes = c.TimerMinutes,
            DueAtMs = scheduledMs,
            Timezone = doc.Timezone,
            AckMode = ackMode,
            NagPolicyJson = new NagPolicy(10, c.NagMaxCount ?? 6, 120).ToJson()
        };

        var occ = new Occurrence
        {
            Id = RecurrenceEngine.MakeOccurrenceId(task.Id, triggerType, scheduledMs),
            TaskId = task.Id,
            ScheduledAtMs = scheduledMs,
            State = state,
            SnoozeUntilMs = TestVectorPaths.ParseNullableIsoToUtcMs(c.SnoozeUntilIso),
            NagCount = c.NagCount,
            NextFireAtMs = TestVectorPaths.ParseNullableIsoToUtcMs(c.NextFireAtIso),
            CompletedAtMs = TestVectorPaths.ParseNullableIsoToUtcMs(c.CompletedAtIso)
        };

        PresentationModel model = ReminderPresentation.Of(
            occurrence: occ,
            task: task,
            nowMs: TestVectorPaths.ParseIsoToUtcMs(c.NowIso),
            tz: tz,
            isLeadReminder: c.IsLeadReminder,
            firedLeadMinutes: c.FiredLeadMinutes,
            timerStartedAtMs: TestVectorPaths.ParseNullableIsoToUtcMs(c.TimerStartedAtIso),
            timezoneId: doc.Timezone);

        Assert.Equal(ParseKind(c.ExpectKind), model.Kind);
        Assert.Equal(c.ExpectTitle, model.Title);
        Assert.Equal(ParseAccent(c.ExpectAccent), model.Accent);

        if (c.ExpectSubtitleContains is not null)
        {
            foreach (string token in c.ExpectSubtitleContains)
            {
                Assert.Contains(token, model.Subtitle);
            }
        }

        if (c.ExpectChronoCountDown.HasValue)
        {
            Assert.NotNull(model.Chronometer);
            Assert.Equal(c.ExpectChronoCountDown.Value, model.Chronometer!.CountDown);
        }

        if (c.ExpectActions is not null)
        {
            Assert.Equal(
                c.ExpectActions.Select(ParseActionKind).ToArray(),
                model.EffectiveActions.Select(a => a.Kind).ToArray());
        }

        if (c.ExpectThirdActionLabel is not null)
        {
            Assert.True(model.EffectiveActions.Count >= 3);
            Assert.Equal(c.ExpectThirdActionLabel, model.EffectiveActions[2].Label);
        }

        if (c.ExpectIsPriorDayDelivered.HasValue)
        {
            Assert.Equal(c.ExpectIsPriorDayDelivered.Value, model.IsPriorDayDelivered);
        }

        if (c.ExpectNeedsAttention.HasValue)
        {
            Assert.Equal(c.ExpectNeedsAttention.Value, model.NeedsAttention);
        }

        if (c.ExpectMinProgress.HasValue)
        {
            Assert.NotNull(model.Progress);
            Assert.True(model.Progress!.Value >= c.ExpectMinProgress.Value,
                $"case={c.Name} expected progress >= {c.ExpectMinProgress.Value}, got {model.Progress.Value}");
        }

        if (c.ExpectMaxProgress.HasValue)
        {
            Assert.NotNull(model.Progress);
            Assert.True(model.Progress!.Value <= c.ExpectMaxProgress.Value,
                $"case={c.Name} expected progress <= {c.ExpectMaxProgress.Value}, got {model.Progress.Value}");
        }
    }

    [Fact]
    public void PresentationVectors_CoverAllTwelveKinds()
    {
        PresentationVectorsDoc doc = LoadDoc();
        Assert.True(doc.Cases.Count >= 40, $"Expected >= 40 vector cases, got {doc.Cases.Count}");

        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(doc.Timezone);
        var seenKinds = new HashSet<PresentationKind>();

        foreach (PresentationCase c in doc.Cases)
        {
            TriggerType triggerType = EnumWireExtensions.ParseTriggerType(c.TriggerType);
            long? scheduledMs = TestVectorPaths.ParseNullableIsoToUtcMs(c.ScheduledAtIso);
            var task = new TaskItem
            {
                Id = $"task-{c.Name}",
                Title = c.Title,
                TriggerType = triggerType,
                TimerMinutes = c.TimerMinutes,
                DueAtMs = scheduledMs,
                Timezone = doc.Timezone,
                AckMode = EnumWireExtensions.ParseAckMode(c.AckMode),
                NagPolicyJson = new NagPolicy(10, c.NagMaxCount ?? 6, 120).ToJson()
            };
            var occ = new Occurrence
            {
                Id = RecurrenceEngine.MakeOccurrenceId(task.Id, triggerType, scheduledMs),
                TaskId = task.Id,
                ScheduledAtMs = scheduledMs,
                State = EnumWireExtensions.ParseOccurrenceState(c.State),
                SnoozeUntilMs = TestVectorPaths.ParseNullableIsoToUtcMs(c.SnoozeUntilIso),
                NagCount = c.NagCount,
                NextFireAtMs = TestVectorPaths.ParseNullableIsoToUtcMs(c.NextFireAtIso),
                CompletedAtMs = TestVectorPaths.ParseNullableIsoToUtcMs(c.CompletedAtIso)
            };

            PresentationModel model = ReminderPresentation.Of(
                occ, task, TestVectorPaths.ParseIsoToUtcMs(c.NowIso), tz,
                c.IsLeadReminder, c.FiredLeadMinutes,
                TestVectorPaths.ParseNullableIsoToUtcMs(c.TimerStartedAtIso),
                doc.Timezone);
            seenKinds.Add(model.Kind);
        }

        Assert.Equal(Enum.GetValues<PresentationKind>().ToHashSet(), seenKinds);
    }

    [Fact]
    public void IndicatorAccent_MatchesAndroidCrossSurfaceSemantics()
    {
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone("Asia/Shanghai");
        long nowMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-02T14:00:00+08:00");
        long futureMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-02T19:00:00+08:00");
        long pastDayMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-01T18:00:00+08:00");

        // 1. Future ALARM -> DANGER red ring across Today/Plan/Detail/Tray (V2-16)
        var futureAlarmTask = new TaskItem { Id = "t1", Title = "强提醒任务", TriggerType = TriggerType.Once, AckMode = AckMode.Alarm, DueAtMs = futureMs, Timezone = "Asia/Shanghai" };
        var futureAlarmOcc = new Occurrence { Id = "o1", TaskId = "t1", ScheduledAtMs = futureMs, State = OccurrenceState.Pending };
        Assert.Equal(PresentationAccent.Danger, ReminderPresentation.Of(futureAlarmOcc, futureAlarmTask, nowMs, tz, timezoneId: "Asia/Shanghai").IndicatorAccent);

        // 2. Future NOTIFY -> ACCENT
        var futureNotifyTask = new TaskItem { Id = "t2", Title = "普通任务", TriggerType = TriggerType.Once, AckMode = AckMode.Notify, DueAtMs = futureMs, Timezone = "Asia/Shanghai" };
        var futureNotifyOcc = new Occurrence { Id = "o2", TaskId = "t2", ScheduledAtMs = futureMs, State = OccurrenceState.Pending };
        Assert.Equal(PresentationAccent.Accent, ReminderPresentation.Of(futureNotifyOcc, futureNotifyTask, nowMs, tz, timezoneId: "Asia/Shanghai").IndicatorAccent);

        // 3. Delivered NOTIFY -> NEUTRAL
        var deliveredOcc = new Occurrence { Id = "o3", TaskId = "t2", ScheduledAtMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-02T10:00:00+08:00"), State = OccurrenceState.Fired };
        Assert.Equal(PresentationAccent.Neutral, ReminderPresentation.Of(deliveredOcc, futureNotifyTask, nowMs, tz, timezoneId: "Asia/Shanghai").IndicatorAccent);

        // 4. Overdue CONFIRM -> DANGER; Overdue NOTIFY -> NEUTRAL (D11)
        var overdueConfirmTask = new TaskItem { Id = "t3", Title = "需确认逾期", TriggerType = TriggerType.Once, AckMode = AckMode.Confirm, DueAtMs = pastDayMs, Timezone = "Asia/Shanghai" };
        var overdueConfirmOcc = new Occurrence { Id = "o4", TaskId = "t3", ScheduledAtMs = pastDayMs, State = OccurrenceState.Pending };
        Assert.Equal(PresentationAccent.Danger, ReminderPresentation.Of(overdueConfirmOcc, overdueConfirmTask, nowMs, tz, timezoneId: "Asia/Shanghai").IndicatorAccent);

        var overdueNotifyOcc = new Occurrence { Id = "o5", TaskId = "t2", ScheduledAtMs = pastDayMs, State = OccurrenceState.Pending };
        Assert.Equal(PresentationAccent.Neutral, ReminderPresentation.Of(overdueNotifyOcc, futureNotifyTask, nowMs, tz, timezoneId: "Asia/Shanghai").IndicatorAccent);

        // 5. Running timer -> WARNING; Overtime timer -> DANGER
        var timerTask = new TaskItem { Id = "t4", Title = "煮面", TriggerType = TriggerType.Timer, AckMode = AckMode.Confirm, TimerMinutes = 10, Timezone = "Asia/Shanghai" };
        var runningTimer = new Occurrence { Id = "o6", TaskId = "t4", ScheduledAtMs = nowMs + 5 * 60_000L, State = OccurrenceState.Pending };
        var overtimeTimer = new Occurrence { Id = "o7", TaskId = "t4", ScheduledAtMs = nowMs - 2 * 60_000L, State = OccurrenceState.Fired };
        Assert.Equal(PresentationAccent.Warning, ReminderPresentation.Of(runningTimer, timerTask, nowMs, tz, timezoneId: "Asia/Shanghai").IndicatorAccent);
        Assert.Equal(PresentationAccent.Danger, ReminderPresentation.Of(overtimeTimer, timerTask, nowMs, tz, timezoneId: "Asia/Shanghai").IndicatorAccent);

        // 6. Done -> SUCCESS; Skipped -> NEUTRAL
        var doneOcc = new Occurrence { Id = "o8", TaskId = "t2", ScheduledAtMs = futureMs, State = OccurrenceState.Done, CompletedAtMs = nowMs };
        var skippedOcc = new Occurrence { Id = "o9", TaskId = "t2", ScheduledAtMs = futureMs, State = OccurrenceState.Skipped, CompletedAtMs = nowMs };
        Assert.Equal(PresentationAccent.Success, ReminderPresentation.Of(doneOcc, futureNotifyTask, nowMs, tz, timezoneId: "Asia/Shanghai").IndicatorAccent);
        Assert.Equal(PresentationAccent.Neutral, ReminderPresentation.Of(skippedOcc, futureNotifyTask, nowMs, tz, timezoneId: "Asia/Shanghai").IndicatorAccent);
    }

    private static PresentationKind ParseKind(string raw) => raw.Trim().ToUpperInvariant() switch
    {
        "TIMER_OVERTIME" => PresentationKind.TimerOvertime,
        "TIMER_RUNNING" => PresentationKind.TimerRunning,
        "ALARM_RINGING" => PresentationKind.AlarmRinging,
        "NAGGING" => PresentationKind.Nagging,
        "DELIVERED" => PresentationKind.Delivered,
        "LEAD_WARNING" => PresentationKind.LeadWarning,
        "SNOOZED" => PresentationKind.Snoozed,
        "OVERDUE" => PresentationKind.Overdue,
        "PAST_DUE_TODAY" => PresentationKind.PastDueToday,
        "MISSED" => PresentationKind.Missed,
        "UPCOMING" => PresentationKind.Upcoming,
        "DONE" => PresentationKind.Done,
        _ => throw new ArgumentOutOfRangeException(nameof(raw), raw, "Unknown PresentationKind")
    };

    private static PresentationAccent ParseAccent(string raw) => raw.Trim().ToUpperInvariant() switch
    {
        "DANGER" => PresentationAccent.Danger,
        "WARNING" => PresentationAccent.Warning,
        "ACCENT" => PresentationAccent.Accent,
        "AI" => PresentationAccent.Ai,
        "SUCCESS" => PresentationAccent.Success,
        "NEUTRAL" => PresentationAccent.Neutral,
        _ => throw new ArgumentOutOfRangeException(nameof(raw), raw, "Unknown PresentationAccent")
    };

    private static PresentationActionKind ParseActionKind(string raw) => raw.Trim().ToUpperInvariant() switch
    {
        "DONE" => PresentationActionKind.Done,
        "EXTEND_5M" => PresentationActionKind.Extend5m,
        "EXTEND_10M" => PresentationActionKind.Extend10m,
        "SNOOZE_10M" => PresentationActionKind.Snooze10m,
        "SNOOZE_1H" => PresentationActionKind.Snooze1h,
        "SNOOZE_TONIGHT" => PresentationActionKind.SnoozeTonight,
        "ACKNOWLEDGE" => PresentationActionKind.Acknowledge,
        "OPEN" => PresentationActionKind.Open,
        "RESCHEDULE" => PresentationActionKind.Reschedule,
        "REOPEN" => PresentationActionKind.Reopen,
        _ => throw new ArgumentOutOfRangeException(nameof(raw), raw, "Unknown PresentationActionKind")
    };
}
