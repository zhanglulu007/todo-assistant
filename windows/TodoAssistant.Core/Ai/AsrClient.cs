using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;

namespace TodoAssistant.Core.Ai;

/// <summary>
/// Cloud Speech-to-Text (ASR) client supporting DeepSeek native ASR (POST /v1/tools/asr)
/// and OpenAI-compatible transcriptions (POST /v1/audio/transcriptions) per spec/ai-assistant.md §2.2.
/// </summary>
public sealed class AsrClient
{
    public const int MaxAudioBytes = 8 * 1024 * 1024; // 8 MiB per spec §2.2

    private readonly HttpClient _httpClient;

    public AsrClient(HttpClient httpClient)
    {
        _httpClient = httpClient ?? throw new ArgumentNullException(nameof(httpClient));
    }

    public static string BuildDeepSeekAsrUrl(string? baseUrl)
    {
        string clean = string.IsNullOrWhiteSpace(baseUrl)
            ? "https://api.deepseek.com"
            : baseUrl.Trim();
        clean = clean.TrimEnd('/');
        if (clean.EndsWith("/v1", StringComparison.OrdinalIgnoreCase))
        {
            clean = clean[..^3].TrimEnd('/');
        }

        return $"{clean}/v1/tools/asr";
    }

    public static string BuildOpenAiAsrUrl(string? asrBaseUrl)
    {
        string clean = string.IsNullOrWhiteSpace(asrBaseUrl)
            ? throw new InvalidOperationException("请先在设置中填写 OpenAI 兼容语音接口地址（ASR Base URL）。")
            : asrBaseUrl.Trim().TrimEnd('/');

        if (clean.EndsWith("/audio/transcriptions", StringComparison.OrdinalIgnoreCase))
        {
            return clean;
        }

        return clean.EndsWith("/v1", StringComparison.OrdinalIgnoreCase)
            ? $"{clean}/audio/transcriptions"
            : $"{clean}/v1/audio/transcriptions";
    }

    public async Task<AsrTranscriptionResult> TranscribeAsync(
        byte[] wavAudioBytes,
        AiRuntimeConfig config,
        string? llmApiKey,
        string? asrApiKey = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(wavAudioBytes);
        ArgumentNullException.ThrowIfNull(config);

        if (wavAudioBytes.Length == 0)
        {
            throw new InvalidOperationException("未录制到有效音频，请重试。");
        }

        if (wavAudioBytes.Length > MaxAudioBytes)
        {
            throw new InvalidOperationException("录音文件超过 8 MiB 上限，请缩短录音时长后重试。");
        }

        return config.AsrProvider switch
        {
            AsrProvider.DeepSeek => await TranscribeDeepSeekAsync(wavAudioBytes, config, llmApiKey, asrApiKey, cancellationToken).ConfigureAwait(false),
            AsrProvider.OpenAiCompatible => await TranscribeOpenAiCompatibleAsync(wavAudioBytes, config, llmApiKey, asrApiKey, cancellationToken).ConfigureAwait(false),
            AsrProvider.None => throw new InvalidOperationException("云端语音识别已禁用。请在「设置 → AI 智能助手与语音配置」中开启，或使用 Windows 听写（Win + H）。"),
            _ => throw new InvalidOperationException($"不支持的语音服务提供商：{config.AsrProvider}")
        };
    }

    private async Task<AsrTranscriptionResult> TranscribeDeepSeekAsync(
        byte[] wavAudioBytes,
        AiRuntimeConfig config,
        string? llmApiKey,
        string? asrApiKey,
        CancellationToken cancellationToken)
    {
        // P1-9: DeepSeek native ASR authenticates against LlmBaseUrl and MUST use llmApiKey
        // (never send a stale third-party OpenAI-compatible asrApiKey to DeepSeek).
        string key = !string.IsNullOrWhiteSpace(llmApiKey)
            ? llmApiKey.Trim()
            : asrApiKey?.Trim() ?? string.Empty;

        if (string.IsNullOrEmpty(key))
        {
            throw new InvalidOperationException("未配置 DeepSeek API Key，请先在设置中保存密钥后再使用语音识别。");
        }

        // S-27: DeepSeek ASR always uses LlmBaseUrl (never stale AsrBaseUrl left over from OpenAI-compatible mode).
        string url = BuildDeepSeekAsrUrl(config.LlmBaseUrl);

        using var form = new MultipartFormDataContent();
        var fileContent = new ByteArrayContent(wavAudioBytes);
        fileContent.Headers.ContentType = new MediaTypeHeaderValue("audio/wav");
        form.Add(fileContent, "file", "speech.wav");

        using var request = new HttpRequestMessage(HttpMethod.Post, url)
        {
            Content = form
        };
        request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", key);

        return await SendAndParseAsync(request, cancellationToken).ConfigureAwait(false);
    }

    private async Task<AsrTranscriptionResult> TranscribeOpenAiCompatibleAsync(
        byte[] wavAudioBytes,
        AiRuntimeConfig config,
        string? llmApiKey,
        string? asrApiKey,
        CancellationToken cancellationToken)
    {
        // S-28: OpenAI-compatible ASR strictly uses asrApiKey and NEVER leaks llmApiKey (per spec/ai-assistant.md §2.1).
        string url = BuildOpenAiAsrUrl(config.AsrBaseUrl);
        string key = asrApiKey?.Trim() ?? string.Empty;
        string model = string.IsNullOrWhiteSpace(config.AsrModel)
            ? "whisper-1"
            : config.AsrModel.Trim();

        using var form = new MultipartFormDataContent();
        var fileContent = new ByteArrayContent(wavAudioBytes);
        fileContent.Headers.ContentType = new MediaTypeHeaderValue("audio/wav");
        form.Add(fileContent, "file", "speech.wav");
        form.Add(new StringContent(model, Encoding.UTF8), "model");

        using var request = new HttpRequestMessage(HttpMethod.Post, url)
        {
            Content = form
        };
        if (!string.IsNullOrEmpty(key))
        {
            request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", key);
        }

        return await SendAndParseAsync(request, cancellationToken).ConfigureAwait(false);
    }

    private async Task<AsrTranscriptionResult> SendAndParseAsync(
        HttpRequestMessage request,
        CancellationToken cancellationToken)
    {
        using HttpResponseMessage response = await _httpClient.SendAsync(request, cancellationToken).ConfigureAwait(false);
        string body = await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);

        if (!response.IsSuccessStatusCode)
        {
            string err = ExtractError(body);
            string msg = string.IsNullOrEmpty(err)
                ? $"语音识别请求失败（HTTP {(int)response.StatusCode}）。"
                : $"语音识别请求失败（HTTP {(int)response.StatusCode}）：{err}";
            throw new InvalidOperationException(msg);
        }

        try
        {
            using JsonDocument doc = JsonDocument.Parse(body);
            JsonElement root = doc.RootElement;
            string text = root.TryGetProperty("text", out JsonElement textElem) && textElem.ValueKind == JsonValueKind.String
                ? textElem.GetString()?.Trim() ?? string.Empty
                : string.Empty;

            long? durationMs = root.TryGetProperty("duration_ms", out JsonElement durElem) &&
                               durElem.ValueKind == JsonValueKind.Number &&
                               durElem.TryGetInt64(out long dur)
                ? dur
                : null;

            string? requestId = root.TryGetProperty("request_id", out JsonElement reqElem) &&
                                reqElem.ValueKind == JsonValueKind.String
                ? reqElem.GetString()
                : null;

            return new AsrTranscriptionResult(text, durationMs, requestId);
        }
        catch (JsonException ex)
        {
            throw new InvalidOperationException($"语音识别返回了无法解析的 JSON：{ex.Message}", ex);
        }
    }

    private static string ExtractError(string body)
    {
        if (string.IsNullOrWhiteSpace(body))
        {
            return string.Empty;
        }

        try
        {
            using JsonDocument doc = JsonDocument.Parse(body);
            if (doc.RootElement.TryGetProperty("error", out JsonElement err))
            {
                if (err.ValueKind == JsonValueKind.Object &&
                    err.TryGetProperty("message", out JsonElement msg) &&
                    msg.ValueKind == JsonValueKind.String)
                {
                    return msg.GetString()?.Trim() ?? string.Empty;
                }

                if (err.ValueKind == JsonValueKind.String)
                {
                    return err.GetString()?.Trim() ?? string.Empty;
                }
            }

            if (doc.RootElement.TryGetProperty("message", out JsonElement rootMsg) &&
                rootMsg.ValueKind == JsonValueKind.String)
            {
                return rootMsg.GetString()?.Trim() ?? string.Empty;
            }
        }
        catch (JsonException)
        {
            // Ignore
        }

        string trimmed = body.Trim();
        return trimmed.Length > 160 ? trimmed[..160] + "…" : trimmed;
    }
}
