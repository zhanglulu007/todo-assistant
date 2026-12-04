using System.Text.Json;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class AttentionVectorTests
{
    private sealed record AttentionVectorsDoc(
        int Version,
        string Timezone,
        string NowIso,
        List<AttentionCase> Cases);

    private sealed record AttentionCase(
        string Name,
        string TriggerType,
        string AckMode,
        string State,
        string? ScheduledAtIso = null,
        string? SnoozeUntilIso = null,
        string? Timezone = null,
        string? NowIso = null,
        string ExpectClass = "");

    private static readonly JsonSerializerOptions JsonOptions = new() { PropertyNameCaseInsensitive = true };

    private static AttentionVectorsDoc LoadDoc()
    {
        string json = File.ReadAllText(TestVectorPaths.GetVectorFilePath("attention_vectors.json"));
        return JsonSerializer.Deserialize<AttentionVectorsDoc>(json, JsonOptions)
            ?? throw new InvalidOperationException("Failed to load attention_vectors.json");
    }

    public static IEnumerable<object[]> AttentionCases() =>
        LoadDoc().Cases.Select(c => new object[] { c.Name });

    [Theory]
    [MemberData(nameof(AttentionCases))]
    public void AttentionVector_MatchesExpectedClass(string caseName)
    {
        AttentionVectorsDoc doc = LoadDoc();
        AttentionCase c = doc.Cases.Single(x => x.Name == caseName);
        string tz = c.Timezone ?? doc.Timezone;
        long nowMs = TestVectorPaths.ParseIsoToUtcMs(c.NowIso ?? doc.NowIso);
        long? scheduledMs = c.ScheduledAtIso is not null ? TestVectorPaths.ParseIsoToUtcMs(c.ScheduledAtIso) : null;
        long? snoozeMs = c.SnoozeUntilIso is not null ? TestVectorPaths.ParseIsoToUtcMs(c.SnoozeUntilIso) : null;

        var task = new TaskItem
        {
            Id = $"task-{c.Name}",
            Title = c.Name,
            TriggerType = EnumWireExtensions.ParseTriggerType(c.TriggerType),
            AckMode = EnumWireExtensions.ParseAckMode(c.AckMode),
            DueAtMs = scheduledMs,
            Timezone = tz
        };
        var occ = new Occurrence
        {
            Id = RecurrenceEngine.MakeOccurrenceId(task.Id, task.TriggerType, scheduledMs),
            TaskId = task.Id,
            ScheduledAtMs = scheduledMs,
            SnoozeUntilMs = snoozeMs,
            State = EnumWireExtensions.ParseOccurrenceState(c.State)
        };

        AttentionClass actual = AttentionRules.Classify(occ, task, nowMs, tz);
        AttentionClass expected = AttentionClassExtensions.ParseAttentionClass(c.ExpectClass);
        Assert.Equal(expected, actual);
    }

    [Fact]
    public void AttentionVectors_CoverAllSixClassesAndAtLeast20Cases()
    {
        AttentionVectorsDoc doc = LoadDoc();
        Assert.True(doc.Cases.Count >= 20);
        HashSet<AttentionClass> seen = doc.Cases
            .Select(c => AttentionClassExtensions.ParseAttentionClass(c.ExpectClass))
            .ToHashSet();
        Assert.Equal(Enum.GetValues<AttentionClass>().ToHashSet(), seen);
    }
}
