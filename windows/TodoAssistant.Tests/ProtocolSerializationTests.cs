using System.Text.Json;
using TodoAssistant.Core.Protocol;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class ProtocolSerializationTests
{
    [Fact]
    public void PingResponse_SerializesToExactSpecContract()
    {
        var payload = new PingResponse
        {
            App = ProtocolConstants.AppId,
            Protocol = ProtocolConstants.ProtocolVersion,
            DeviceId = "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192",
            DeviceName = "DESKTOP-ABC",
            Platform = ProtocolConstants.PlatformWindows,
            ServerTime = 1764316800000L
        };

        string json = JsonSerializer.Serialize(payload, ProtocolJsonContext.Default.PingResponse);

        using var doc = JsonDocument.Parse(json);
        JsonElement root = doc.RootElement;

        Assert.Equal(JsonValueKind.Object, root.ValueKind);

        string[] propertyNames = root.EnumerateObject().Select(p => p.Name).ToArray();
        Assert.Equal(
            new[] { "app", "protocol", "deviceId", "deviceName", "platform", "serverTime" },
            propertyNames);

        Assert.Equal("todoassistant", root.GetProperty("app").GetString());
        Assert.Equal(1, root.GetProperty("protocol").GetInt32());
        Assert.Equal("0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192", root.GetProperty("deviceId").GetString());
        Assert.Equal("DESKTOP-ABC", root.GetProperty("deviceName").GetString());
        Assert.Equal("windows", root.GetProperty("platform").GetString());
        Assert.Equal(1764316800000L, root.GetProperty("serverTime").GetInt64());

        var roundTripped = JsonSerializer.Deserialize(json, ProtocolJsonContext.Default.PingResponse);
        Assert.Equal(payload, roundTripped);
    }
}
