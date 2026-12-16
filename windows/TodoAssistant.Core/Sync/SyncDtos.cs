using System.Text.Json.Serialization;
using TodoAssistant.Core.Protocol;

namespace TodoAssistant.Core.Sync;

/// <summary>
/// AES-256-GCM payload encryption wrapper as defined in spec/protocol.md §3.4.
/// </summary>
public sealed record EncryptedEnvelope
{
    public int V { get; init; } = ProtocolConstants.ProtocolVersion;
    public required string Nonce { get; init; }
    public required string Ciphertext { get; init; }
}

/// <summary>
/// Decrypted request body for POST /api/v1/pair (spec/protocol.md §5.2).
/// </summary>
public sealed record PairRequest
{
    public required string PairingToken { get; init; }
    public required string DeviceId { get; init; }
    public required string DeviceName { get; init; }
    public required string Platform { get; init; }
}

/// <summary>
/// Decrypted response body for POST /api/v1/pair (spec/protocol.md §5.2).
/// </summary>
public sealed record PairResponse
{
    public bool Paired { get; init; } = true;
    public required string ServerDeviceId { get; init; }
    public required string ServerDeviceName { get; init; }
    public long ServerTime { get; init; }
}

/// <summary>
/// Wire DTO container for all 5 synced tables (spec/protocol.md §4.1).
/// localSeq is strictly local and MUST NOT be transmitted on the wire.
/// </summary>
public sealed record SyncChangeset
{
    public List<SyncTaskDto> Tasks { get; init; } = [];
    public List<SyncOccurrenceDto> Occurrences { get; init; } = [];
    public List<SyncTagDto> Tags { get; init; } = [];
    public List<SyncTaskTagDto> TaskTags { get; init; } = [];
    public List<SyncActionLogDto> ActionLogs { get; init; } = [];

    [JsonIgnore]
    public int TotalCount =>
        Tasks.Count + Occurrences.Count + Tags.Count + TaskTags.Count + ActionLogs.Count;

    [JsonIgnore]
    public bool IsEmpty => TotalCount == 0;
}

public sealed record SyncTaskDto
{
    public required string Id { get; init; }
    public required string Title { get; init; }
    public string Notes { get; init; } = string.Empty;
    public required string TriggerType { get; init; }

    [JsonPropertyName("rrule")]
    public string? RRule { get; init; }

    public int? IntervalDays { get; init; }
    public int? TimerMinutes { get; init; }
    public long? DueAtMs { get; init; }
    public int? TimeOfDayMinutes { get; init; }
    public required string Timezone { get; init; }
    public string LeadRemindersJson { get; init; } = "[]";
    public int? LunarMonth { get; init; }
    public int? LunarDay { get; init; }
    public bool LunarIsLeap { get; init; }
    public required string AckMode { get; init; }
    public required string NagPolicyJson { get; init; }
    public required string CalendarMode { get; init; }
    public string SubtasksJson { get; init; } = "[]";
    public bool Archived { get; init; }
    public long CreatedAtMs { get; init; }
    public long UpdatedAtMs { get; init; }
    public required string Hlc { get; init; }
    public bool Deleted { get; init; }
}

public sealed record SyncOccurrenceDto
{
    public required string Id { get; init; }
    public required string TaskId { get; init; }
    public long? ScheduledAtMs { get; init; }
    public required string State { get; init; }
    public long? SnoozeUntilMs { get; init; }
    public int NagCount { get; init; }
    public string FiredLeadIndicesJson { get; init; } = "[]";
    public long? NextFireAtMs { get; init; }
    public long? LastFiredAtMs { get; init; }
    public long? CompletedAtMs { get; init; }
    public long UpdatedAtMs { get; init; }
    public required string Hlc { get; init; }
    public bool Deleted { get; init; }
}

public sealed record SyncTagDto
{
    public required string Id { get; init; }
    public required string Name { get; init; }
    public required string ColorHex { get; init; }
    public required string Hlc { get; init; }
    public bool Deleted { get; init; }
}

public sealed record SyncTaskTagDto
{
    public required string TaskId { get; init; }
    public required string TagId { get; init; }
    public required string Hlc { get; init; }
    public bool Deleted { get; init; }
}

public sealed record SyncActionLogDto
{
    public required string Id { get; init; }
    public required string OccurrenceId { get; init; }
    public required string TaskId { get; init; }
    public required string Action { get; init; }
    public required string DeviceId { get; init; }
    public long AtMs { get; init; }
    public string? PayloadJson { get; init; }
}

/// <summary>
/// Decrypted request body for POST /api/v1/sync/pull (spec/protocol.md §5.3).
/// </summary>
public sealed record SyncPullRequest
{
    public long SinceSeq { get; init; }
    public string? ClientDigest { get; init; }
    public bool Full { get; init; }
}

/// <summary>
/// Decrypted response body for POST /api/v1/sync/pull (spec/protocol.md §5.3).
/// </summary>
public sealed record SyncPullResponse
{
    public long ServerSeq { get; init; }
    public required string ServerDigest { get; init; }
    public long ServerTime { get; init; }
    public bool IsFull { get; init; }
    public SyncChangeset Changes { get; init; } = new();
}

/// <summary>
/// Decrypted request body for POST /api/v1/sync/push (spec/protocol.md §5.4).
/// </summary>
public sealed record SyncPushRequest
{
    public long ClientSeq { get; init; }
    public string? ClientDigest { get; init; }
    public SyncChangeset Changes { get; init; } = new();
}

/// <summary>
/// Decrypted response body for POST /api/v1/sync/push (spec/protocol.md §5.4).
/// </summary>
public sealed record SyncPushResponse
{
    public bool Accepted { get; init; } = true;
    public long PrePushServerSeq { get; init; }
    public long ServerSeq { get; init; }
    public required string ServerDigest { get; init; }
    public long ServerTime { get; init; }
    public int AppliedCount { get; init; }
    public bool DigestMatched { get; init; }
}

/// <summary>
/// Server -> Client WebSocket message (spec/protocol.md §5.7): hello, data_changed, pong.
/// </summary>
public sealed record WsServerMessage
{
    public required string Type { get; init; }

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? ServerDeviceId { get; init; }

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public long? ServerSeq { get; init; }

    public long ServerTime { get; init; }

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? OriginDeviceId { get; init; }
}

/// <summary>
/// Client -> Server WebSocket message (spec/protocol.md §5.7): ping.
/// </summary>
public sealed record WsClientMessage
{
    public required string Type { get; init; }

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public long? AtMs { get; init; }
}

/// <summary>
/// Unicast UDP response to TODOASSIST_DISCOVER 1 (spec/protocol.md §2.1).
/// </summary>
public sealed record UdpDiscoveryResponse
{
    public string App { get; init; } = ProtocolConstants.AppId;
    public int Protocol { get; init; } = ProtocolConstants.ProtocolVersion;
    public required string DeviceId { get; init; }
    public required string DeviceName { get; init; }
    public string Platform { get; init; } = ProtocolConstants.PlatformWindows;
    public long ServerTime { get; init; }
    public int Port { get; init; }
}

/// <summary>
/// Persisted paired device record stored in SQLite table sync_peers.
/// </summary>
public sealed record SyncPeerRecord(
    string DeviceId,
    string DeviceName,
    string Platform,
    string SharedSecretB64,
    long PairedAtMs,
    long? LastSyncAtMs,
    long LastClientSeq,
    bool Revoked);

/// <summary>
/// Standard JSON error response payload (e.g. 401 clock_skew / invalid_signature / etc.).
/// </summary>
public sealed record ErrorResponse
{
    public required string Error { get; init; }

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public long? ServerTime { get; init; }

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? Message { get; init; }
}

/// <summary>
/// F-14: Cross-platform local JSON backup envelope identical to Android LocalBackupBundle.
/// </summary>
public sealed record LocalBackupBundle
{
    public int Version { get; init; } = 1;
    public long ExportedAtMs { get; init; }
    public SyncChangeset Changeset { get; init; } = new();
}

[JsonSourceGenerationOptions(
    PropertyNamingPolicy = JsonKnownNamingPolicy.CamelCase,
    PropertyNameCaseInsensitive = true,
    DefaultIgnoreCondition = JsonIgnoreCondition.Never,
    WriteIndented = false)]
[JsonSerializable(typeof(EncryptedEnvelope))]
[JsonSerializable(typeof(PairRequest))]
[JsonSerializable(typeof(PairResponse))]
[JsonSerializable(typeof(SyncChangeset))]
[JsonSerializable(typeof(SyncTaskDto))]
[JsonSerializable(typeof(SyncOccurrenceDto))]
[JsonSerializable(typeof(SyncTagDto))]
[JsonSerializable(typeof(SyncTaskTagDto))]
[JsonSerializable(typeof(SyncActionLogDto))]
[JsonSerializable(typeof(SyncPullRequest))]
[JsonSerializable(typeof(SyncPullResponse))]
[JsonSerializable(typeof(SyncPushRequest))]
[JsonSerializable(typeof(SyncPushResponse))]
[JsonSerializable(typeof(WsServerMessage))]
[JsonSerializable(typeof(WsClientMessage))]
[JsonSerializable(typeof(UdpDiscoveryResponse))]
[JsonSerializable(typeof(SyncPeerRecord))]
[JsonSerializable(typeof(ErrorResponse))]
[JsonSerializable(typeof(LocalBackupBundle))]
public sealed partial class SyncJsonContext : JsonSerializerContext
{
}

[JsonSourceGenerationOptions(
    PropertyNamingPolicy = JsonKnownNamingPolicy.CamelCase,
    PropertyNameCaseInsensitive = true,
    DefaultIgnoreCondition = JsonIgnoreCondition.Never,
    WriteIndented = true)]
[JsonSerializable(typeof(LocalBackupBundle))]
public sealed partial class BackupJsonContext : JsonSerializerContext
{
}
