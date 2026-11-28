using System.Buffers.Binary;
using System.Security.Cryptography;

namespace TodoAssistant.Core.Identity;

/// <summary>
/// RFC 9562 UUIDv7 generator with guaranteed strict monotonicity within the same millisecond.
/// Uses a 48-bit Unix epoch millisecond timestamp, a 12-bit monotonic counter (rand_a) seeded
/// with cryptographic randomness when the millisecond advances, and 62 bits of cryptographic
/// randomness (rand_b).
/// </summary>
public sealed class UuidV7Generator
{
    private const ushort MaxSequence = 0x0FFF;

    private readonly TimeProvider _timeProvider;
    private readonly Lock _sync = new();

    private long _lastTimestampMs = -1;
    private ushort _sequence;

    public static UuidV7Generator Shared { get; } = new();

    public UuidV7Generator(TimeProvider? timeProvider = null)
    {
        _timeProvider = timeProvider ?? TimeProvider.System;
    }

    public Guid NextGuid()
    {
        Span<byte> bytes = stackalloc byte[16];
        FillBytes(bytes);
        return new Guid(bytes, bigEndian: true);
    }

    public string NextString() => NextGuid().ToString("D");

    public void FillBytes(Span<byte> destination)
    {
        if (destination.Length < 16)
        {
            throw new ArgumentException("Destination buffer must be at least 16 bytes.", nameof(destination));
        }

        long timestampMs;
        ushort seq;

        Span<byte> randomBytes = stackalloc byte[10];
        RandomNumberGenerator.Fill(randomBytes);

        lock (_sync)
        {
            long nowMs = _timeProvider.GetUtcNow().ToUnixTimeMilliseconds();
            if (nowMs < 0)
            {
                nowMs = 0;
            }

            if (nowMs > _lastTimestampMs)
            {
                _lastTimestampMs = nowMs;
                // Seed the 12-bit sequence with random bits while leaving headroom (upper bit 0)
                // so normal bursts stay within the same millisecond without immediate rollover.
                _sequence = (ushort)(BinaryPrimitives.ReadUInt16BigEndian(randomBytes[..2]) & 0x07FF);
            }
            else
            {
                // Same millisecond or slight clock regression: increment monotonically.
                if (_sequence < MaxSequence)
                {
                    _sequence++;
                }
                else
                {
                    _lastTimestampMs++;
                    _sequence = 0;
                }
            }

            timestampMs = _lastTimestampMs;
            seq = _sequence;
        }

        // Bytes 0..5: 48-bit big-endian Unix timestamp in milliseconds
        destination[0] = (byte)(timestampMs >> 40);
        destination[1] = (byte)(timestampMs >> 32);
        destination[2] = (byte)(timestampMs >> 24);
        destination[3] = (byte)(timestampMs >> 16);
        destination[4] = (byte)(timestampMs >> 8);
        destination[5] = (byte)timestampMs;

        // Bytes 6..7: 4-bit version (0111 = 7) + 12-bit monotonic sequence (rand_a)
        destination[6] = (byte)(0x70 | ((seq >> 8) & 0x0F));
        destination[7] = (byte)(seq & 0xFF);

        // Bytes 8..15: 2-bit variant (10) + 62-bit random (rand_b)
        randomBytes.Slice(2, 8).CopyTo(destination.Slice(8, 8));
        destination[8] = (byte)((destination[8] & 0x3F) | 0x80);
    }

    public static long ExtractUnixTimeMilliseconds(Guid uuid)
    {
        Span<byte> bytes = stackalloc byte[16];
        uuid.TryWriteBytes(bytes, bigEndian: true, out _);

        return ((long)bytes[0] << 40)
             | ((long)bytes[1] << 32)
             | ((long)bytes[2] << 24)
             | ((long)bytes[3] << 16)
             | ((long)bytes[4] << 8)
             | bytes[5];
    }
}
