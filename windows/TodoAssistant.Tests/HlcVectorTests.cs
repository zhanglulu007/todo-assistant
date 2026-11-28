using System.Text.Json;
using TodoAssistant.Core.Clock;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class HlcVectorTests
{
    private sealed record HlcVectorsDoc(
        int Version,
        List<FormatCase> FormatCases,
        List<OrderingCase> OrderingCases,
        List<SequenceCase> SequenceCases);

    private sealed record FormatCase(string Name, long PhysicalMs, int Counter, string DeviceId, string Expected);
    private sealed record OrderingCase(string Name, string A, string B, int ExpectedSign);
    private sealed record SequenceCase(string Name, string DeviceId, long InitialPhysicalMs, int InitialCounter, List<SequenceStep> Steps);
    private sealed record SequenceStep(string Op, long NowMs, string? RemoteHlc, string Expected);

    private static readonly JsonSerializerOptions JsonOptions = new() { PropertyNameCaseInsensitive = true };

    private static HlcVectorsDoc LoadDoc()
    {
        string json = File.ReadAllText(TestVectorPaths.GetVectorFilePath("hlc_vectors.json"));
        return JsonSerializer.Deserialize<HlcVectorsDoc>(json, JsonOptions)
            ?? throw new InvalidOperationException("Failed to load hlc_vectors.json");
    }

    public static IEnumerable<object[]> FormatCases() =>
        LoadDoc().FormatCases.Select(c => new object[] { c.Name });

    public static IEnumerable<object[]> OrderingCases() =>
        LoadDoc().OrderingCases.Select(c => new object[] { c.Name });

    public static IEnumerable<object[]> SequenceCases() =>
        LoadDoc().SequenceCases.Select(c => new object[] { c.Name });

    [Theory]
    [MemberData(nameof(FormatCases))]
    public void FormatVector_MatchesExpectedAndRoundTrips(string caseName)
    {
        FormatCase c = LoadDoc().FormatCases.Single(x => x.Name == caseName);

        string formatted = HlcClock.Format(c.PhysicalMs, c.Counter, c.DeviceId);
        Assert.Equal(c.Expected, formatted);

        ParsedHlc parsed = HlcClock.Parse(formatted);
        Assert.Equal(c.PhysicalMs, parsed.PhysicalMs);
        Assert.Equal((ushort)c.Counter, parsed.Counter);
        Assert.Equal(c.DeviceId, parsed.DeviceId);
    }

    [Theory]
    [MemberData(nameof(OrderingCases))]
    public void OrderingVector_MatchesExpectedOrdinalSign(string caseName)
    {
        OrderingCase c = LoadDoc().OrderingCases.Single(x => x.Name == caseName);

        int sign = Math.Sign(HlcClock.CompareOrdinal(c.A, c.B));
        Assert.Equal(c.ExpectedSign, sign);
        Assert.Equal(-c.ExpectedSign, Math.Sign(HlcClock.CompareOrdinal(c.B, c.A)));
    }

    [Theory]
    [MemberData(nameof(SequenceCases))]
    public void SequenceVector_MatchesEveryStep(string caseName)
    {
        SequenceCase c = LoadDoc().SequenceCases.Single(x => x.Name == caseName);
        var clock = new HlcClock(c.DeviceId, c.InitialPhysicalMs, (ushort)c.InitialCounter);

        string? prev = null;
        foreach (SequenceStep step in c.Steps)
        {
            string actual = step.Op switch
            {
                "tick" => clock.Tick(step.NowMs),
                "receive" => clock.Receive(step.RemoteHlc!, step.NowMs),
                _ => throw new InvalidOperationException($"Unknown op: {step.Op}")
            };

            Assert.Equal(step.Expected, actual);
            if (prev is not null)
            {
                Assert.True(HlcClock.CompareOrdinal(prev, actual) < 0, $"HLC must strictly increase: {prev} -> {actual}");
            }

            prev = actual;
        }
    }

    [Fact]
    public void SeedFromExisting_AdvancesClockState()
    {
        var clock = new HlcClock("0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192");
        clock.SeedFromExisting("001764316805000-000A-0192f0c4-6f1e-7c3a-9b2d-4a5e6f708199");

        string next = clock.Tick(1764316800000);
        Assert.Equal("001764316805000-000B-0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192", next);
    }
}
