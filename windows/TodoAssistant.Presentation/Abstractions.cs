using System.Globalization;
using System.Text;
using TodoAssistant.Core.Models;

namespace TodoAssistant.Presentation;

public interface IClock
{
    DateTimeOffset UtcNow { get; }
}

public sealed class SystemClock : IClock
{
    public static SystemClock Instance { get; } = new();
    public DateTimeOffset UtcNow => DateTimeOffset.UtcNow;
}

public interface IUiDispatcher
{
    bool HasThreadAccess { get; }
    void RunOnUi(Action action);
    Task RunOnUiAsync(Func<Task> action);
}

public interface IPowerEvents
{
    event EventHandler? SystemResumed;
}

public enum CatchUpReason
{
    SleepResume,
    AppNotRunning,
    QuietHoursEnded,
    SimultaneousDue
}

public interface INotificationSink
{
    void SetOccurrenceActionHandler(Func<string, string, bool, Task<bool>> handler);

    /// <summary>
    /// P2-17: Binds the occurrence action handler and awaits replay of any queued cold-start
    /// Toast activations before startup catch-up runs.
    /// </summary>
    Task BindOccurrenceActionHandlerAndReplayAsync(Func<string, string, bool, Task<bool>> handler)
    {
        SetOccurrenceActionHandler(handler);
        return Task.CompletedTask;
    }

    Task<bool> SendOccurrenceNotificationAsync(
        Occurrence occurrence,
        TaskItem task,
        bool isLeadReminder,
        int? leadMinutesFired,
        bool silent = false);

    Task<bool> SendCatchUpSummaryNotificationAsync(
        int missedCount,
        IReadOnlyList<string> topTitles,
        CatchUpReason reason = CatchUpReason.SleepResume);

    Task<bool> SendMissedDigestNotificationAsync(
        int count,
        IReadOnlyList<string> topTitles,
        bool isTest = false);

    Task<bool> SendActionConfirmationToastAsync(string title, string body);

    void RemoveOccurrenceToast(string occurrenceId);
}

/// <summary>
/// N-24: Unicode grapheme-safe truncation and XML 1.0 character sanitization for WinRT Toast payloads.
/// </summary>
public static class ToastTextHelper
{
    public static string SanitizeXmlText(string? input)
    {
        if (string.IsNullOrEmpty(input))
        {
            return string.Empty;
        }

        var sb = new StringBuilder(input.Length);
        for (int i = 0; i < input.Length; i++)
        {
            char c = input[i];
            if (char.IsHighSurrogate(c))
            {
                if (i + 1 < input.Length && char.IsLowSurrogate(input[i + 1]))
                {
                    sb.Append(c);
                    sb.Append(input[i + 1]);
                    i++;
                }

                continue;
            }

            if (char.IsLowSurrogate(c))
            {
                continue;
            }

            if (IsValidXml10Char(c))
            {
                sb.Append(c);
            }
        }

        return sb.ToString();
    }

    public static string? TruncatePreview(string? input, int maxTextElements = 90)
    {
        if (string.IsNullOrWhiteSpace(input))
        {
            return null;
        }

        string cleaned = SanitizeXmlText(input.Trim());
        if (string.IsNullOrEmpty(cleaned))
        {
            return null;
        }

        var info = new StringInfo(cleaned);
        if (info.LengthInTextElements <= maxTextElements)
        {
            return cleaned;
        }

        return info.SubstringByTextElements(0, Math.Max(1, maxTextElements)) + "…";
    }

    private static bool IsValidXml10Char(char c) =>
        c == 0x09 || c == 0x0A || c == 0x0D || (c >= 0x20 && c <= 0xD7FF) || (c >= 0xE000 && c <= 0xFFFD);
}
