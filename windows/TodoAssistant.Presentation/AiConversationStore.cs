using System.Text.Json;
using System.Text.Json.Serialization;

namespace TodoAssistant.Presentation;

public sealed record AiTurnOutcomeItem(
    string Summary,
    string BadgeText,
    bool Success,
    string Message);

public sealed record AiConversationTurn(
    string Id,
    long AtMs,
    string UserInput,
    string AssistantReply,
    string ModeLabel,
    bool UsedOfflineFallback,
    string? FallbackReason,
    IReadOnlyList<AiTurnOutcomeItem> Outcomes);

[JsonSourceGenerationOptions(
    PropertyNamingPolicy = JsonKnownNamingPolicy.CamelCase,
    WriteIndented = true)]
[JsonSerializable(typeof(List<AiConversationTurn>))]
internal sealed partial class AiConversationJsonContext : JsonSerializerContext
{
}

/// <summary>
/// F-28 / U-11: Local-only (never synced) persistence for the last 20 AI assistant conversation turns,
/// plus transient 60-second in-memory WAV retention for one-click "重试识别" when ASR fails.
/// </summary>
public sealed class AiConversationStore
{
    public const int MaxTurns = 20;
    private const int RetainedAudioTtlSeconds = 60;

    private readonly string _filePath;
    private readonly IClock _clock;
    private readonly Lock _lock = new();
    private readonly List<AiConversationTurn> _turns = [];

    private byte[]? _lastFailedWav;
    private DateTimeOffset _lastFailedWavAtUtc;

    public AiConversationStore(string filePath, IClock? clock = null)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(filePath);
        _filePath = filePath;
        _clock = clock ?? SystemClock.Instance;
        LoadFromDisk();
    }

    public IReadOnlyList<AiConversationTurn> GetTurns()
    {
        lock (_lock)
        {
            return _turns.ToList();
        }
    }

    public void AddOrUpdateTurn(AiConversationTurn turn)
    {
        ArgumentNullException.ThrowIfNull(turn);
        lock (_lock)
        {
            int idx = _turns.FindIndex(t => string.Equals(t.Id, turn.Id, StringComparison.Ordinal));
            if (idx >= 0)
            {
                _turns[idx] = turn;
            }
            else
            {
                _turns.Add(turn);
                while (_turns.Count > MaxTurns)
                {
                    _turns.RemoveAt(0);
                }
            }

            SaveToDiskUnsafe();
        }
    }

    public void ClearTurns()
    {
        lock (_lock)
        {
            _turns.Clear();
            SaveToDiskUnsafe();
        }
    }

    public void RetainFailedAudio(byte[] wavBytes)
    {
        if (wavBytes is null || wavBytes.Length <= 44)
        {
            return;
        }

        lock (_lock)
        {
            _lastFailedWav = wavBytes;
            _lastFailedWavAtUtc = _clock.UtcNow;
        }
    }

    public byte[]? TryGetRetainedAudio()
    {
        lock (_lock)
        {
            if (_lastFailedWav is null)
            {
                return null;
            }

            if ((_clock.UtcNow - _lastFailedWavAtUtc).TotalSeconds > RetainedAudioTtlSeconds)
            {
                _lastFailedWav = null;
                return null;
            }

            return _lastFailedWav;
        }
    }

    public void ClearRetainedAudio()
    {
        lock (_lock)
        {
            _lastFailedWav = null;
        }
    }

    private void LoadFromDisk()
    {
        try
        {
            if (!File.Exists(_filePath))
            {
                return;
            }

            string json = File.ReadAllText(_filePath);
            List<AiConversationTurn>? parsed = JsonSerializer.Deserialize(json, AiConversationJsonContext.Default.ListAiConversationTurn);
            if (parsed is { Count: > 0 })
            {
                _turns.Clear();
                foreach (AiConversationTurn t in parsed.TakeLast(MaxTurns))
                {
                    _turns.Add(t);
                }
            }
        }
        catch
        {
            // Ignore malformed local history; start fresh cleanly.
        }
    }

    private void SaveToDiskUnsafe()
    {
        try
        {
            string? dir = Path.GetDirectoryName(_filePath);
            if (!string.IsNullOrEmpty(dir))
            {
                Directory.CreateDirectory(dir);
            }

            string json = JsonSerializer.Serialize(_turns, AiConversationJsonContext.Default.ListAiConversationTurn);
            string temp = $"{_filePath}.{Guid.NewGuid():N}.tmp";
            File.WriteAllText(temp, json);
            File.Move(temp, _filePath, overwrite: true);
        }
        catch
        {
            // Best-effort local history persistence.
        }
    }
}
