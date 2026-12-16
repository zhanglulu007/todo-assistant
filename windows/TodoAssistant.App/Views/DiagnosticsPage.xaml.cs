using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Controls;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.Views;

public sealed partial class DiagnosticsPage : Page, IRefreshablePage
{
    public DiagnosticsViewModel ViewModel { get; }

    public DiagnosticsPage()
    {
        ViewModel = App.Services.GetRequiredService<DiagnosticsViewModel>();
        InitializeComponent();
    }

    public Task RefreshAsync() => ViewModel.RefreshNetworkAndFirewallAsync();

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        ViewModel.DetachCollectionHandlers();
    }

    private void CopyPingUrl_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: string ip } && !string.IsNullOrWhiteSpace(ip))
        {
            ViewModel.CopyPingUrl(ip);
        }
    }

    private void ClearEventLog_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement anchor)
        {
            ConfirmFlyoutHelper.ShowDestructiveConfirm(
                anchor,
                title: "确认清空所有事件日志？",
                description: "清空后本地数据库中的通知与同步历史记录将无法恢复。",
                confirmText: "确认清空",
                onConfirmedAsync: () => ViewModel.ClearEventLogAsync());
        }
    }

    public static bool HasText(string? value) => !string.IsNullOrWhiteSpace(value);

    public static bool NotBool(bool value) => !value;

    public static Visibility BoolToVis(bool value) => value ? Visibility.Visible : Visibility.Collapsed;

    public static Visibility HasMetaVis(string? reminderId, string? details) =>
        (!string.IsNullOrWhiteSpace(reminderId) || !string.IsNullOrWhiteSpace(details))
            ? Visibility.Visible
            : Visibility.Collapsed;

    public static string HealthTone(bool ok) => ok ? "Success" : "Danger";

    public static string WarnHealthTone(bool ok) => ok ? "Success" : "Warning";

    public static string CountTone(int count) => count > 0 ? "Success" : "Neutral";

    public static string FormatReady(bool ok) => ok ? "正常" : "异常";

    public static string FormatRunning(bool ok) => ok ? "运行中" : "未启动";

    public static string FormatRule(bool ok) => ok ? "已放行" : "未配置";

    public static string FormatPeerAndWs(int peers, int ws) => $"{peers} 台 / {ws} 在线";

    public static string FormatElapsedMs(long elapsedMs) => $"{elapsedMs} ms";

    public static string FormatTime(long unixMs) =>
        RelativeTimeFormatter.FormatDiagnosticLogTime(unixMs);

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
