using System.Text.Json.Serialization;

namespace TodoAssistant.Core.Protocol;

public static class ProtocolConstants
{
    public const string AppId = "todoassistant";
    public const int ProtocolVersion = 1;
    public const string PlatformWindows = "windows";
    public const string PlatformAndroid = "android";

    public const int DefaultHttpPort = 52817;
    public const int DefaultUdpDiscoveryPort = 52818;

    public const string MdnsServiceType = "_todoassist._tcp";
    public const string MdnsDomain = "local.";
}

/// <summary>
/// Response payload for GET /api/v1/ping as defined in spec/protocol.md.
/// </summary>
public sealed record PingResponse
{
    public string App { get; init; } = ProtocolConstants.AppId;
    public int Protocol { get; init; } = ProtocolConstants.ProtocolVersion;
    public required string DeviceId { get; init; }
    public required string DeviceName { get; init; }
    public string Platform { get; init; } = ProtocolConstants.PlatformWindows;
    public long ServerTime { get; init; }
}

[JsonSourceGenerationOptions(
    PropertyNamingPolicy = JsonKnownNamingPolicy.CamelCase,
    DefaultIgnoreCondition = JsonIgnoreCondition.Never,
    WriteIndented = false)]
[JsonSerializable(typeof(PingResponse))]
public sealed partial class ProtocolJsonContext : JsonSerializerContext
{
}
