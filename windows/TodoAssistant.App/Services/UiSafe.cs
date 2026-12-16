using System.Collections.Concurrent;
using System.Runtime.InteropServices;
using Microsoft.Extensions.Logging;
using Windows.ApplicationModel.DataTransfer;

namespace TodoAssistant.App.Services;

/// <summary>
/// S-09: Centralized safe wrapper for async void UI event handlers, single-flight action guards,
/// and COM-resilient clipboard writes.
/// </summary>
public static class UiSafe
{
    private static readonly ConcurrentDictionary<string, byte> InFlightKeys = new(StringComparer.Ordinal);

    public static async void Run(
        Func<Task> action,
        string context,
        Action<string>? onError = null,
        ILogger? logger = null)
    {
        try
        {
            await action();
        }
        catch (OperationCanceledException)
        {
            // Normal cancellation.
        }
        catch (Exception ex)
        {
            logger?.LogError(ex, "UI action failed in {Context}.", context);
            App.WriteCrashLog($"UiSafe:{context}", ex);
            string friendly = FormatFriendlyError(context);
            if (onError is not null)
            {
                onError(friendly);
            }
            else
            {
                App.ShowGlobalBanner(friendly, Microsoft.UI.Xaml.Controls.InfoBarSeverity.Error);
            }
        }
    }

    public static async Task RunOnceAsync(
        string key,
        Func<Task> action,
        string context,
        Action<string>? onError = null,
        ILogger? logger = null)
    {
        if (!InFlightKeys.TryAdd(key, 0))
        {
            return;
        }

        try
        {
            await action();
        }
        catch (OperationCanceledException)
        {
            // Normal cancellation.
        }
        catch (Exception ex)
        {
            logger?.LogError(ex, "UI single-flight action failed in {Context}.", context);
            App.WriteCrashLog($"UiSafe:{context}", ex);
            string friendly = FormatFriendlyError(context);
            if (onError is not null)
            {
                onError(friendly);
            }
            else
            {
                App.ShowGlobalBanner(friendly, Microsoft.UI.Xaml.Controls.InfoBarSeverity.Error);
            }
        }
        finally
        {
            InFlightKeys.TryRemove(key, out _);
        }
    }

    private static string FormatFriendlyError(string context) =>
        string.IsNullOrWhiteSpace(context)
            ? "操作未能完成，请稍后重试。"
            : $"{context}未能完成，请稍后重试。";
}

/// <summary>
/// S-09: Retries WinRT Clipboard writes up to 2 times when another app briefly locks the clipboard (COMException).
/// </summary>
public static class ClipboardHelper
{
    public static bool TrySetText(string text)
    {
        for (int attempt = 0; attempt < 3; attempt++)
        {
            try
            {
                var pkg = new DataPackage();
                pkg.SetText(text);
                Clipboard.SetContent(pkg);
                Clipboard.Flush();
                return true;
            }
            catch (COMException) when (attempt < 2)
            {
                Thread.Sleep(40 * (attempt + 1));
            }
            catch
            {
                return false;
            }
        }

        return false;
    }
}
