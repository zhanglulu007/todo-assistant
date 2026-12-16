using System.Net;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text.Json;
using Microsoft.Data.Sqlite;

namespace TodoAssistant.Presentation;

public sealed record UserFacingErrorInfo(
    string FriendlyMessage,
    string TechnicalDetails);

/// <summary>
/// I-12 / N-55: Translates technical exceptions into calm, actionable Chinese copy
/// so raw exception messages (ex.Message) never leak into user-facing UI banners or dialogs.
/// </summary>
public static class UserFacingError
{
    public static UserFacingErrorInfo From(Exception ex, string? context = null)
    {
        ArgumentNullException.ThrowIfNull(ex);
        string friendly = MapMessage(ex, context);
        string details = $"[{DateTimeOffset.Now:O}] Context={context ?? "general"}\n{ex}";
        return new UserFacingErrorInfo(friendly, details);
    }

    private static string MapMessage(Exception ex, string? context)
    {
        switch (ex)
        {
            case HttpRequestException httpEx:
                return httpEx.StatusCode switch
                {
                    HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden => "API Key 无效或权限不足，请在设置中检查密钥配置。",
                    HttpStatusCode.TooManyRequests => "接口请求过于频繁，请稍后再试。",
                    HttpStatusCode.NotFound => "模型或语音接口地址不可用，请检查 Base URL 配置。",
                    >= HttpStatusCode.InternalServerError => "云端服务暂时不可用，请稍后重试或切换离线规则解析。",
                    _ => "网络连接失败，请检查网络或代理设置后重试。"
                };

            case TaskCanceledException or TimeoutException:
                return string.IsNullOrWhiteSpace(context)
                    ? "请求超时，请检查网络连接后重试。"
                    : $"{context}超时，请检查网络连接后重试。";

            case SqliteException sqlEx:
                return sqlEx.SqliteErrorCode switch
                {
                    5 or 6 => "本地数据正忙，请稍后再试。",
                    13 => "磁盘空间不足，无法写入本地数据。",
                    8 => "数据库当前处于只读保护模式，无法修改数据。",
                    19 => "数据完整性校验未通过，操作已取消。",
                    _ => "本地数据读写失败，请稍后重试。"
                };

            case UnauthorizedAccessException:
                return "没有足够的系统权限访问目标路径，请检查文件夹权限。";

            case IOException:
                return "文件正被其他程序占用或磁盘不可写入，请稍后重试。";

            case CryptographicException:
                return "本机密钥加解密失败，请重新保存 API Key 或检查 Windows 凭据状态。";

            case JsonException:
                return "返回的数据格式异常，请稍后重试。";

            case InvalidOperationException when context?.Contains("录音", StringComparison.Ordinal) == true:
                return "未能打开麦克风设备，请检查系统麦克风权限与连接状态。";

            case ArgumentException:
                return string.IsNullOrWhiteSpace(context)
                    ? "输入的参数无效，请检查后重试。"
                    : $"{context}参数无效，请检查输入后重试。";

            default:
                return string.IsNullOrWhiteSpace(context)
                    ? "操作未能完成，请稍后重试。"
                    : $"{context}未能完成，请稍后重试。";
        }
    }
}
