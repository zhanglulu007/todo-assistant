using System.Text.Json;
using System.Text.Json.Serialization;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Models;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class NlParserVectorTests
{
    private static readonly Lazy<NlVectorDocument> s_vectors = new(LoadVectors);

    public static IEnumerable<object[]> OfflineParseCases()
    {
        NlVectorDocument doc = s_vectors.Value;
        foreach (OfflineParseCase c in doc.OfflineParseCases)
        {
            yield return [c.Id, c];
        }
    }

    public static IEnumerable<object[]> ToolCallNormalizationCases()
    {
        NlVectorDocument doc = s_vectors.Value;
        foreach (ToolCallNormalizationCase c in doc.ToolCallNormalizationCases)
        {
            yield return [c.Id, c];
        }
    }

    [Fact]
    public void VectorFile_ContainsAllExpectedCases()
    {
        NlVectorDocument doc = s_vectors.Value;
        Assert.Equal(34, doc.OfflineParseCases.Count);
        Assert.Equal(3, doc.ToolCallNormalizationCases.Count);
    }

    [Theory]
    [MemberData(nameof(OfflineParseCases))]
    public void OfflineParse_MatchesGoldenVector(string caseId, OfflineParseCase testCase)
    {
        NlVectorDocument doc = s_vectors.Value;
        long nowMs = TestVectorPaths.ParseIsoToUtcMs(doc.ReferenceNowIso);

        AiPlanResult plan = OfflineNaturalLanguageParser.Parse(
            inputText: testCase.Input,
            nowMs: nowMs,
            timezone: doc.Timezone,
            existingTimerTitles: doc.ExistingTimerTitles,
            defaultAckMode: AckMode.Notify,
            defaultCalendarMode: CalendarMode.Display);

        Assert.True(
            plan.Operations.Count == testCase.ExpectedOperations.Count,
            $"[{caseId}] Expected {testCase.ExpectedOperations.Count} operations for '{testCase.Input}', got {plan.Operations.Count}.");

        for (int i = 0; i < testCase.ExpectedOperations.Count; i++)
        {
            AssertOperationMatches(caseId, i, testCase.ExpectedOperations[i], plan.Operations[i]);
        }
    }

    [Theory]
    [MemberData(nameof(ToolCallNormalizationCases))]
    public void NormalizeToolCall_MatchesGoldenVector(string caseId, ToolCallNormalizationCase testCase)
    {
        AiOperation? op = OfflineNaturalLanguageParser.NormalizeToolCall(
            testCase.ToolName,
            testCase.ArgumentsJson,
            AckMode.Notify,
            CalendarMode.Display);

        Assert.NotNull(op);
        AssertOperationMatches(caseId, 0, testCase.Expected, op!);
    }

    private static void AssertOperationMatches(string caseId, int index, ExpectedOperation expected, AiOperation actual)
    {
        string ctx = $"[{caseId}#{index}]";

        if (expected.Kind is not null)
        {
            Assert.Equal(expected.Kind, actual.Kind.ToWireString());
        }

        if (expected.Risk is not null)
        {
            Assert.Equal(expected.Risk, actual.Risk.ToWireString());
        }

        if (expected.Title is not null)
        {
            Assert.True(
                string.Equals(expected.Title, actual.Title, StringComparison.Ordinal),
                $"{ctx} Title expected '{expected.Title}' but got '{actual.Title}'.");
        }

        if (expected.TaskTitleHint is not null)
        {
            Assert.True(
                string.Equals(expected.TaskTitleHint, actual.TaskTitleHint, StringComparison.Ordinal),
                $"{ctx} TaskTitleHint expected '{expected.TaskTitleHint}' but got '{actual.TaskTitleHint}'.");
        }

        if (expected.TriggerType is not null)
        {
            Assert.True(
                actual.TriggerType.HasValue && expected.TriggerType == actual.TriggerType.Value.ToWireString(),
                $"{ctx} TriggerType expected '{expected.TriggerType}' but got '{actual.TriggerType?.ToWireString()}'.");
        }

        if (expected.DueAtIso is not null)
        {
            Assert.True(
                string.Equals(expected.DueAtIso, actual.DueAtIso, StringComparison.Ordinal),
                $"{ctx} DueAtIso expected '{expected.DueAtIso}' but got '{actual.DueAtIso}'.");
        }

        if (expected.RRule is not null)
        {
            Assert.True(
                string.Equals(expected.RRule, actual.RRule, StringComparison.Ordinal),
                $"{ctx} RRule expected '{expected.RRule}' but got '{actual.RRule}'.");
        }

        if (expected.IntervalDays.HasValue)
        {
            Assert.Equal(expected.IntervalDays.Value, actual.IntervalDays);
        }

        if (expected.TimerMinutes.HasValue)
        {
            Assert.Equal(expected.TimerMinutes.Value, actual.TimerMinutes);
        }

        if (expected.TimeOfDayMinutes.HasValue)
        {
            Assert.Equal(expected.TimeOfDayMinutes.Value, actual.TimeOfDayMinutes);
        }

        if (expected.LunarMonth.HasValue)
        {
            Assert.Equal(expected.LunarMonth.Value, actual.LunarMonth);
        }

        if (expected.LunarDay.HasValue)
        {
            Assert.Equal(expected.LunarDay.Value, actual.LunarDay);
        }

        if (expected.LunarIsLeap.HasValue)
        {
            Assert.Equal(expected.LunarIsLeap.Value, actual.LunarIsLeap);
        }

        if (expected.AckMode is not null)
        {
            Assert.True(
                actual.AckMode.HasValue && expected.AckMode == actual.AckMode.Value.ToWireString(),
                $"{ctx} AckMode expected '{expected.AckMode}' but got '{actual.AckMode?.ToWireString()}'.");
        }

        if (expected.LeadReminders is not null)
        {
            Assert.NotNull(actual.LeadReminders);
            Assert.Equal(expected.LeadReminders, actual.LeadReminders);
        }

        if (expected.Tags is not null)
        {
            Assert.NotNull(actual.Tags);
            Assert.Equal(expected.Tags, actual.Tags);
        }

        if (expected.Action is not null)
        {
            Assert.Equal(expected.Action, actual.Action);
        }

        if (expected.SnoozeMinutes.HasValue)
        {
            Assert.Equal(expected.SnoozeMinutes.Value, actual.SnoozeMinutes);
        }

        if (expected.Preset is not null)
        {
            Assert.Equal(expected.Preset, actual.Preset);
        }

        if (expected.Scope is not null)
        {
            Assert.Equal(expected.Scope, actual.Scope);
        }

        if (expected.DaysAhead.HasValue)
        {
            Assert.Equal(expected.DaysAhead.Value, actual.DaysAhead);
        }
    }

    private static NlVectorDocument LoadVectors()
    {
        string path = TestVectorPaths.GetVectorFilePath("nl_parser_vectors.json");
        string json = File.ReadAllText(path);
        return JsonSerializer.Deserialize<NlVectorDocument>(json, new JsonSerializerOptions
        {
            PropertyNameCaseInsensitive = true
        }) ?? throw new InvalidOperationException("Failed to deserialize nl_parser_vectors.json");
    }

    public sealed class NlVectorDocument
    {
        [JsonPropertyName("referenceNowIso")]
        public string ReferenceNowIso { get; set; } = string.Empty;

        [JsonPropertyName("timezone")]
        public string Timezone { get; set; } = "Asia/Shanghai";

        [JsonPropertyName("existingTimerTitles")]
        public List<string> ExistingTimerTitles { get; set; } = [];

        [JsonPropertyName("offlineParseCases")]
        public List<OfflineParseCase> OfflineParseCases { get; set; } = [];

        [JsonPropertyName("toolCallNormalizationCases")]
        public List<ToolCallNormalizationCase> ToolCallNormalizationCases { get; set; } = [];
    }

    public sealed class OfflineParseCase
    {
        [JsonPropertyName("id")]
        public string Id { get; set; } = string.Empty;

        [JsonPropertyName("input")]
        public string Input { get; set; } = string.Empty;

        [JsonPropertyName("expectedOperations")]
        public List<ExpectedOperation> ExpectedOperations { get; set; } = [];
    }

    public sealed class ToolCallNormalizationCase
    {
        [JsonPropertyName("id")]
        public string Id { get; set; } = string.Empty;

        [JsonPropertyName("toolName")]
        public string ToolName { get; set; } = string.Empty;

        [JsonPropertyName("argumentsJson")]
        public string ArgumentsJson { get; set; } = string.Empty;

        [JsonPropertyName("expected")]
        public ExpectedOperation Expected { get; set; } = new();
    }

    public sealed class ExpectedOperation
    {
        public string? Kind { get; set; }
        public string? Risk { get; set; }
        public string? Title { get; set; }
        public string? TaskTitleHint { get; set; }
        public string? TriggerType { get; set; }
        public string? DueAtIso { get; set; }
        public string? RRule { get; set; }
        public int? IntervalDays { get; set; }
        public int? TimerMinutes { get; set; }
        public int? TimeOfDayMinutes { get; set; }
        public int? LunarMonth { get; set; }
        public int? LunarDay { get; set; }
        public bool? LunarIsLeap { get; set; }
        public string? AckMode { get; set; }
        public List<int>? LeadReminders { get; set; }
        public List<string>? Tags { get; set; }
        public string? Action { get; set; }
        public int? SnoozeMinutes { get; set; }
        public string? Preset { get; set; }
        public string? Scope { get; set; }
        public int? DaysAhead { get; set; }
    }
}
