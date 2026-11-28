using System.Text.RegularExpressions;
using TodoAssistant.Core.Identity;
using Xunit;

namespace TodoAssistant.Tests;

public sealed partial class UuidV7GeneratorTests
{
    [GeneratedRegex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")]
    private static partial Regex UuidV7Regex();

    private sealed class FixedTimeProvider : TimeProvider
    {
        private DateTimeOffset _utcNow;

        public FixedTimeProvider(DateTimeOffset utcNow) => _utcNow = utcNow;

        public void SetUtcNow(DateTimeOffset utcNow) => _utcNow = utcNow;

        public override DateTimeOffset GetUtcNow() => _utcNow;
    }

    [Fact]
    public void NextGuid_MatchesRfc9562FormatVersionAndVariant()
    {
        var fixedNow = DateTimeOffset.FromUnixTimeMilliseconds(1764316800000);
        var generator = new UuidV7Generator(new FixedTimeProvider(fixedNow));

        Guid id = generator.NextGuid();
        string text = id.ToString("D");

        Assert.Matches(UuidV7Regex(), text);
        Assert.Equal(7, id.Version);
        Assert.Equal(1764316800000, UuidV7Generator.ExtractUnixTimeMilliseconds(id));

        Span<byte> bytes = stackalloc byte[16];
        Assert.True(id.TryWriteBytes(bytes, bigEndian: true, out _));
        Assert.Equal(0x70, bytes[6] & 0xF0);
        Assert.Equal(0x80, bytes[8] & 0xC0);
    }

    [Fact]
    public void NextString_IsStrictlyMonotonicWithinSameMillisecond()
    {
        var fixedNow = DateTimeOffset.FromUnixTimeMilliseconds(1764316800123);
        var generator = new UuidV7Generator(new FixedTimeProvider(fixedNow));

        const int count = 5000; // Exceeds 12-bit sequence (4096) to verify rollover too.
        var generated = new string[count];
        for (int i = 0; i < count; i++)
        {
            generated[i] = generator.NextString();
            Assert.Matches(UuidV7Regex(), generated[i]);
        }

        for (int i = 1; i < count; i++)
        {
            Assert.True(
                string.CompareOrdinal(generated[i - 1], generated[i]) < 0,
                $"UUIDv7 not strictly increasing at index {i}: '{generated[i - 1]}' >= '{generated[i]}'");
        }
    }

    [Fact]
    public void NextString_HandlesSlightClockRegressionMonotonically()
    {
        var clock = new FixedTimeProvider(DateTimeOffset.FromUnixTimeMilliseconds(1764316805000));
        var generator = new UuidV7Generator(clock);

        string first = generator.NextString();
        clock.SetUtcNow(DateTimeOffset.FromUnixTimeMilliseconds(1764316804000));
        string second = generator.NextString();

        Assert.True(string.CompareOrdinal(first, second) < 0);
    }
}
