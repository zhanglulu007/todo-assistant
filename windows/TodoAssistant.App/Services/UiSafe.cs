using System.Collections.Concurrent;
using System.Runtime.InteropServices;
using Microsoft.Extensions.Logging;
using TodoAssistant.App.Views;
using TodoAssistant.Presentation;
using Windows.ApplicationModel.DataTransfer;

namespace TodoAssistant.App.Services;

/// <summary>
/// S-09 / N-55: Centralized safe wrapper for async void UI event handlers, single-flight action guards,
/// UserFacingError mapping with technical-detail copy, and COM-resilient clipboard writes.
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
            ReportError(ex, context, onError, logger);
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
            ReportError(ex, context, onError, logger);
        }
        finally
        {
            InFlightKeys.TryRemove(key, out _);
        }
    }

    private static void ReportError(Exception ex, string context, Action<string>? onError, ILogger? logger)
    {
        logger?.LogError(ex, "UI action failed in {Context}.", context);
        // P1-14: Write to a valid Windows filename (never "UiSafe:{context}" with ':', which creates an NTFS ADS).
        App.WriteCrashLog("ui-errors", new InvalidOperationException($"[Context={context}] {ex.Message}", ex));
        UserFacingErrorInfo mapped = UserFacingError.From(ex, context);
        if (onError is not null)
        {
            onError(mapped.FriendlyMessage);
        }
        else
        {
            MainWindow.ShowErrorBanner(mapped.FriendlyMessage, title: context, technicalDetails: mapped.TechnicalDetails);
        }
    }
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
