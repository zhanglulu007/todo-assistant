using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.Core.Ai;

internal sealed class AiSecretsDocument
{
    [JsonPropertyName("version")]
    public int Version { get; set; } = 1;

    [JsonPropertyName("llmApiKeyProtected")]
    public string? LlmApiKeyProtected { get; set; }

    [JsonPropertyName("asrApiKeyProtected")]
    public string? AsrApiKeyProtected { get; set; }
}

[JsonSourceGenerationOptions(
    PropertyNamingPolicy = JsonKnownNamingPolicy.CamelCase,
    WriteIndented = true,
    DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull)]
[JsonSerializable(typeof(AiSecretsDocument))]
internal sealed partial class AiSecretsJsonContext : JsonSerializerContext
{
}

/// <summary>
/// Stores per-device AI API keys exclusively as encrypted Base64 blobs in
/// %LOCALAPPDATA%\TodoAssistant\ai_secrets.json. Plaintext is never persisted or synced.
/// </summary>
public sealed class AiSecretStore
{
    private readonly Lock _sync = new();
    private readonly ISecretProtector _protector;

    public string SecretsFilePath { get; }

    public AiSecretStore(ISecretProtector protector, string? dataDirectory = null)
    {
        _protector = protector ?? throw new ArgumentNullException(nameof(protector));
        SecretsFilePath = AppPaths.GetAiSecretsPath(dataDirectory);
    }

    public bool HasLlmApiKey()
    {
        lock (_sync)
        {
            AiSecretsDocument doc = LoadUnsafe();
            return !string.IsNullOrWhiteSpace(doc.LlmApiKeyProtected);
        }
    }

    public bool HasAsrApiKey()
    {
        lock (_sync)
        {
            AiSecretsDocument doc = LoadUnsafe();
            return !string.IsNullOrWhiteSpace(doc.AsrApiKeyProtected);
        }
    }

    public string GetLlmApiKey()
    {
        lock (_sync)
        {
            AiSecretsDocument doc = LoadUnsafe();
            return UnprotectToString(doc.LlmApiKeyProtected);
        }
    }

    public string GetAsrApiKey()
    {
        lock (_sync)
        {
            AiSecretsDocument doc = LoadUnsafe();
            return UnprotectToString(doc.AsrApiKeyProtected);
        }
    }

    public void SaveLlmApiKey(string? apiKey)
    {
        lock (_sync)
        {
            AiSecretsDocument doc = LoadUnsafe();
            string trimmed = apiKey?.Trim() ?? string.Empty;
            doc.LlmApiKeyProtected = string.IsNullOrEmpty(trimmed) ? null : ProtectFromString(trimmed);
            SaveUnsafe(doc);
        }
    }

    public void SaveAsrApiKey(string? apiKey)
    {
        lock (_sync)
        {
            AiSecretsDocument doc = LoadUnsafe();
            string trimmed = apiKey?.Trim() ?? string.Empty;
            doc.AsrApiKeyProtected = string.IsNullOrEmpty(trimmed) ? null : ProtectFromString(trimmed);
            SaveUnsafe(doc);
        }
    }

    public void ClearLlmApiKey() => SaveLlmApiKey(null);

    public void ClearAsrApiKey() => SaveAsrApiKey(null);

    public void ClearAll()
    {
        lock (_sync)
        {
            SaveUnsafe(new AiSecretsDocument());
        }
    }

    private string ProtectFromString(string plaintext)
    {
        byte[] plainBytes = Encoding.UTF8.GetBytes(plaintext);
        try
        {
            byte[] cipherBytes = _protector.Protect(plainBytes);
            return Convert.ToBase64String(cipherBytes);
        }
        finally
        {
            Array.Clear(plainBytes);
        }
    }

    private string UnprotectToString(string? protectedBase64)
    {
        if (string.IsNullOrWhiteSpace(protectedBase64))
        {
            return string.Empty;
        }

        try
        {
            byte[] cipherBytes = Convert.FromBase64String(protectedBase64);
            byte[] plainBytes = _protector.Unprotect(cipherBytes);
            try
            {
                return Encoding.UTF8.GetString(plainBytes).Trim();
            }
            finally
            {
                Array.Clear(plainBytes);
            }
        }
        catch
        {
            return string.Empty;
        }
    }

    private AiSecretsDocument LoadUnsafe()
    {
        if (!File.Exists(SecretsFilePath))
        {
            return new AiSecretsDocument();
        }

        try
        {
            string json = File.ReadAllText(SecretsFilePath);
            return JsonSerializer.Deserialize(json, AiSecretsJsonContext.Default.AiSecretsDocument)
                ?? new AiSecretsDocument();
        }
        catch
        {
            return new AiSecretsDocument();
        }
    }

    private void SaveUnsafe(AiSecretsDocument doc)
    {
        string? directory = Path.GetDirectoryName(SecretsFilePath);
        if (!string.IsNullOrEmpty(directory))
        {
            Directory.CreateDirectory(directory);
        }

        doc.Version = 1;
        string json = JsonSerializer.Serialize(doc, AiSecretsJsonContext.Default.AiSecretsDocument);
        string tempPath = $"{SecretsFilePath}.{Guid.NewGuid():N}.tmp";
        File.WriteAllText(tempPath, json, Encoding.UTF8);
        File.Move(tempPath, SecretsFilePath, overwrite: true);
    }
}
