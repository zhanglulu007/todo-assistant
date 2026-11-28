using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using TodoAssistant.App.ViewModels;

namespace TodoAssistant.App.Views;

public sealed partial class DiagnosticsPage : Page
{
    public DiagnosticsViewModel ViewModel { get; }

    public DiagnosticsPage()
    {
        ViewModel = App.Services.GetRequiredService<DiagnosticsViewModel>();
        InitializeComponent();
    }

    private void CopyPingUrl_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: string ip } && !string.IsNullOrWhiteSpace(ip))
        {
            ViewModel.CopyPingUrl(ip);
        }
    }

    public static bool HasText(string? value) => !string.IsNullOrWhiteSpace(value);

    public static string FormatElapsedMs(long elapsedMs) => $"{elapsedMs} ms";

    public static string FormatTime(long unixMs) =>
        DateTimeOffset.FromUnixTimeMilliseconds(unixMs).ToLocalTime().ToString("HH:mm:ss");

    public static string FormatMeta(string? reminderId, string? details)
    {
        if (!string.IsNullOrWhiteSpace(reminderId) && !string.IsNullOrWhiteSpace(details))
        {
            return $"id={reminderId} | {details}";
        }

        if (!string.IsNullOrWhiteSpace(reminderId))
        {
            return $"id={reminderId}";
        }

        return details ?? string.Empty;
    }
}
