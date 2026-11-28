using System.Globalization;

namespace TodoAssistant.Core.Clock;

public readonly record struct ParsedHlc(long PhysicalMs, ushort Counter, string DeviceId);

/// <summary>
/// Hybrid Logical Clock (HLC) implementing spec/data-model.md §1.
/// Canonical format: &lt;physicalMs:15 digits zero-padded&gt;-&lt;counter:4 uppercase hex digits&gt;-&lt;deviceId&gt;
/// </summary>
public sealed class HlcClock
{
    private const int MaxCounter = 0xFFFF;
    private const int PhysicalMsLength = 15;
    private const int CounterHexLength = 4;

    private readonly string _deviceId;
    private readonly TimeProvider _timeProvider;
    private readonly Lock _sync = new();

    private long _lastMs;
    private ushort _lastCounter;

    public string DeviceId => _deviceId;

    public HlcClock(
        string deviceId,
        long initialPhysicalMs = 0,
        ushort initialCounter = 0,
        TimeProvider? timeProvider = null)
    {
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            throw new ArgumentException("DeviceId cannot be null or whitespace.", nameof(deviceId));
        }

        if (initialPhysicalMs < 0)
        {
            throw new ArgumentOutOfRangeException(nameof(initialPhysicalMs), "PhysicalMs must be non-negative.");
        }

        _deviceId = deviceId.Trim();
        _lastMs = initialPhysicalMs;
        _lastCounter = initialCounter;
        _timeProvider = timeProvider ?? TimeProvider.System;
    }

    public static string Format(long physicalMs, int counter, string deviceId)
    {
        if (physicalMs < 0)
        {
            throw new ArgumentOutOfRangeException(nameof(physicalMs), "PhysicalMs must be non-negative.");
        }

        if (counter is < 0 or > MaxCounter)
        {
            throw new ArgumentOutOfRangeException(nameof(counter), "Counter must be between 0 and 65535.");
        }

        if (string.IsNullOrWhiteSpace(deviceId))
        {
            throw new ArgumentException("DeviceId cannot be null or whitespace.", nameof(deviceId));
        }

        return string.Create(
            CultureInfo.InvariantCulture,
            $"{physicalMs:D15}-{counter:X4}-{deviceId.Trim()}");
    }

    public static ParsedHlc Parse(string hlc)
    {
        if (!TryParse(hlc, out ParsedHlc parsed))
        {
            throw new FormatException($"Invalid canonical HLC format: '{hlc}'.");
        }

        return parsed;
    }

    public static bool TryParse(string? hlc, out ParsedHlc parsed)
    {
        parsed = default;
        if (string.IsNullOrEmpty(hlc))
        {
            return false;
        }

        // Minimum length: 15 + 1 + 4 + 1 + 1 = 22
        if (hlc.Length < PhysicalMsLength + 1 + CounterHexLength + 1 + 1)
        {
            return false;
        }

        if (hlc[PhysicalMsLength] != '-' || hlc[PhysicalMsLength + 1 + CounterHexLength] != '-')
        {
            return false;
        }

        ReadOnlySpan<char> msSpan = hlc.AsSpan(0, PhysicalMsLength);
        ReadOnlySpan<char> counterSpan = hlc.AsSpan(PhysicalMsLength + 1, CounterHexLength);
        string deviceId = hlc[(PhysicalMsLength + 1 + CounterHexLength + 1)..];

        if (string.IsNullOrWhiteSpace(deviceId))
        {
            return false;
        }

        if (!long.TryParse(msSpan, NumberStyles.None, CultureInfo.InvariantCulture, out long physicalMs) || physicalMs < 0)
        {
            return false;
        }

        if (!ushort.TryParse(counterSpan, NumberStyles.AllowHexSpecifier, CultureInfo.InvariantCulture, out ushort counter))
        {
            return false;
        }

        parsed = new ParsedHlc(physicalMs, counter, deviceId);
        return true;
    }

    public static int CompareOrdinal(string? a, string? b) =>
        string.CompareOrdinal(a, b);

    public void SeedFromExisting(string? maxHlc)
    {
        if (!TryParse(maxHlc, out ParsedHlc parsed))
        {
            return;
        }

        lock (_sync)
        {
            if (parsed.PhysicalMs > _lastMs ||
                (parsed.PhysicalMs == _lastMs && parsed.Counter > _lastCounter))
            {
                _lastMs = parsed.PhysicalMs;
                _lastCounter = parsed.Counter;
            }
        }
    }

    public string Tick(long? nowMs = null)
    {
        long physicalNow = nowMs ?? _timeProvider.GetUtcNow().ToUnixTimeMilliseconds();
        if (physicalNow < 0)
        {
            physicalNow = 0;
        }

        lock (_sync)
        {
            if (physicalNow > _lastMs)
            {
                _lastMs = physicalNow;
                _lastCounter = 0;
            }
            else
            {
                int nextCounter = _lastCounter + 1;
                if (nextCounter > MaxCounter)
                {
                    _lastMs += 1;
                    _lastCounter = 0;
                }
                else
                {
                    _lastCounter = (ushort)nextCounter;
                }
            }

            return Format(_lastMs, _lastCounter, _deviceId);
        }
    }

    public string Receive(string remoteHlc, long? nowMs = null)
    {
        ParsedHlc remote = Parse(remoteHlc);
        long physicalNow = nowMs ?? _timeProvider.GetUtcNow().ToUnixTimeMilliseconds();
        if (physicalNow < 0)
        {
            physicalNow = 0;
        }

        lock (_sync)
        {
            long nextMs = Math.Max(physicalNow, Math.Max(_lastMs, remote.PhysicalMs));
            int nextCounter;

            if (nextMs == _lastMs && nextMs == remote.PhysicalMs)
            {
                nextCounter = Math.Max(_lastCounter, remote.Counter) + 1;
            }
            else if (nextMs == _lastMs)
            {
                nextCounter = _lastCounter + 1;
            }
            else if (nextMs == remote.PhysicalMs)
            {
                nextCounter = remote.Counter + 1;
            }
            else
            {
                nextCounter = 0;
            }

            if (nextCounter > MaxCounter)
            {
                nextMs += 1;
                nextCounter = 0;
            }

            _lastMs = nextMs;
            _lastCounter = (ushort)nextCounter;

            return Format(_lastMs, _lastCounter, _deviceId);
        }
    }
}
