using System.Text.Json.Serialization;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Core.Models;

internal sealed class HolidaysJsonDocument
{
    [JsonPropertyName("version")]
    public int Version { get; set; }

    [JsonPropertyName("source")]
    public string? Source { get; set; }

    [JsonPropertyName("years")]
    public List<int>? Years { get; set; }

    [JsonPropertyName("rest")]
    public List<string>? Rest { get; set; }

    [JsonPropertyName("work")]
    public List<string>? Work { get; set; }
}

[JsonSourceGenerationOptions(
    PropertyNamingPolicy = JsonKnownNamingPolicy.CamelCase,
    DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull)]
[JsonSerializable(typeof(NagPolicy))]
[JsonSerializable(typeof(List<int>))]
[JsonSerializable(typeof(List<SubtaskItem>))]
[JsonSerializable(typeof(QuietHoursWindow))]
[JsonSerializable(typeof(List<QuietHoursWindow>))]
[JsonSerializable(typeof(HolidaysJsonDocument))]
[JsonSerializable(typeof(Dictionary<string, object>))]
[JsonSerializable(typeof(ActionLogPayload))]
internal sealed partial class DomainJsonContext : JsonSerializerContext
{
}

public sealed record ActionLogPayload(
    [property: JsonPropertyName("snoozeMinutes")] int? SnoozeMinutes = null,
    [property: JsonPropertyName("snoozeUntilMs")] long? SnoozeUntilMs = null,
    [property: JsonPropertyName("nagCount")] int? NagCount = null,
    [property: JsonPropertyName("leadMinutes")] int? LeadMinutes = null,
    [property: JsonPropertyName("timerMinutes")] int? TimerMinutes = null,
    [property: JsonPropertyName("undo")] bool? Undo = null,
    [property: JsonPropertyName("from")] string? From = null);
