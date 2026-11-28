using System.Text.Json;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class NagPolicyVectorTests
{
    private sealed record NagVectorsDoc(
        int Version,
        List<StateTransitionCase> StateTransitionCases,
        List<SnoozeTonightCase> SnoozeTonightCases);

    private sealed record StateTransitionCase(
        string Name,
        string AckMode,
        NagPolicy NagPolicy,
        string ScheduledAtIso,
        List<TransitionStep> Steps);

    private sealed record TransitionStep(
        string Op,
        string AtIso,
        string? SnoozeUntilIso,
        bool ExpectNotify,
        string ExpectState,
        int ExpectNagCount,
        string? ExpectNextFireIso);

    private sealed record SnoozeTonightCase(
        string Name,
        string NowIso,
        string Timezone,
        string ExpectedIso);

    private static readonly JsonSerializerOptions JsonOptions = new() { PropertyNameCaseInsensitive = true };

    private static NagVectorsDoc LoadDoc()
    {
        string json = File.ReadAllText(TestVectorPaths.GetVectorFilePath("nag_policy_vectors.json"));
        return JsonSerializer.Deserialize<NagVectorsDoc>(json, JsonOptions)
            ?? throw new InvalidOperationException("Failed to load nag_policy_vectors.json");
    }

    public static IEnumerable<object[]> StateTransitionCases() =>
        LoadDoc().StateTransitionCases.Select(c => new object[] { c.Name });

    public static IEnumerable<object[]> SnoozeTonightCases() =>
        LoadDoc().SnoozeTonightCases.Select(c => new object[] { c.Name });

    [Theory]
    [MemberData(nameof(StateTransitionCases))]
    public void StateTransitionVector_MatchesEveryStep(string caseName)
    {
        StateTransitionCase c = LoadDoc().StateTransitionCases.Single(x => x.Name == caseName);
        long scheduledMs = TestVectorPaths.ParseIsoToUtcMs(c.ScheduledAtIso);

        var task = new TaskItem
        {
            Id = "nag-task",
            Title = c.Name,
            TriggerType = TriggerType.Once,
            DueAtMs = scheduledMs,
            AckMode = EnumWireExtensions.ParseAckMode(c.AckMode),
            NagPolicyJson = c.NagPolicy.ToJson()
        };

        var occ = new Occurrence
        {
            Id = RecurrenceEngine.MakeOccurrenceId(task.Id, TriggerType.Once, scheduledMs),
            TaskId = task.Id,
            ScheduledAtMs = scheduledMs,
            State = OccurrenceState.Pending,
            NextFireAtMs = scheduledMs
        };

        foreach (TransitionStep step in c.Steps)
        {
            long atMs = TestVectorPaths.ParseIsoToUtcMs(step.AtIso);
            bool actualNotify;

            switch (step.Op)
            {
                case "fire":
                {
                    FireTransitionResult res = ReminderStateMachine.OnFire(occ, task, atMs);
                    occ = res.Updated;
                    actualNotify = res.ShouldNotify;
                    break;
                }
                case "snooze":
                {
                    long untilMs = TestVectorPaths.ParseIsoToUtcMs(step.SnoozeUntilIso!);
                    OccurrenceTransitionResult res = ReminderStateMachine.OnSnooze(occ, untilMs, atMs);
                    occ = res.Updated;
                    actualNotify = false;
                    break;
                }
                case "done":
                {
                    OccurrenceTransitionResult res = ReminderStateMachine.OnDone(occ, atMs);
                    occ = res.Updated;
                    actualNotify = false;
                    break;
                }
                case "skip":
                {
                    OccurrenceTransitionResult res = ReminderStateMachine.OnSkip(occ, atMs);
                    occ = res.Updated;
                    actualNotify = false;
                    break;
                }
                default:
                    throw new InvalidOperationException($"Unknown step op: {step.Op}");
            }

            Assert.Equal(step.ExpectNotify, actualNotify);
            Assert.Equal(EnumWireExtensions.ParseOccurrenceState(step.ExpectState), occ.State);
            Assert.Equal(step.ExpectNagCount, occ.NagCount);
            Assert.Equal(TestVectorPaths.ParseNullableIsoToUtcMs(step.ExpectNextFireIso), occ.NextFireAtMs);
        }
    }

    [Theory]
    [MemberData(nameof(SnoozeTonightCases))]
    public void SnoozeTonightVector_MatchesExpected(string caseName)
    {
        SnoozeTonightCase c = LoadDoc().SnoozeTonightCases.Single(x => x.Name == caseName);
        long nowMs = TestVectorPaths.ParseIsoToUtcMs(c.NowIso);
        long expectedMs = TestVectorPaths.ParseIsoToUtcMs(c.ExpectedIso);

        long actualMs = ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, c.Timezone);
        Assert.Equal(expectedMs, actualMs);
    }
}
