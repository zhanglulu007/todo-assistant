using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Settings;
using Windows.ApplicationModel.DataTransfer;

namespace TodoAssistant.App.ViewModels;

public sealed partial class DiagnosticsViewModel : ObservableObject
{
    private readonly NotificationService _notifications;
    private readonly FirewallService _firewall;
    private readonly AppDatabase _database;
    private readonly AppSettings _settings;

    public DiagnosticsState State { get; }

    [ObservableProperty]
    public partial string ActionFeedback { get; set; }

    [ObservableProperty]
    public partial bool IsActionFeedbackOpen { get; set; }

    public DiagnosticsViewModel(
        DiagnosticsState state,
        NotificationService notifications,
        FirewallService firewall,
        AppDatabase database,
        AppSettings settings)
    {
        State = state;
        _notifications = notifications;
        _firewall = firewall;
        _database = database;
        _settings = settings;
        ActionFeedback = string.Empty;
    }

    [RelayCommand]
    private async Task SendImmediateToastAsync()
    {
        var (ok, reminderId, message) = await _notifications.SendTestReminderAsync();
        ShowFeedback(ok ? $"已发送测试提醒（ID: {reminderId[..8]}…）" : $"发送失败：{message}");
    }

    [RelayCommand]
    private async Task ScheduleTenSecondToastAsync()
    {
        var reminder = await _notifications.ScheduleTestReminderInSecondsAsync(10);
        ShowFeedback($"已安排 10 秒后提醒（{reminder.DueAtUtc.ToLocalTime():HH:mm:ss}，ID: {reminder.Id[..8]}…）");
    }

    [RelayCommand]
    private void RefreshNetworkAndFirewall()
    {
        State.RefreshLanAddresses();
        FirewallStatusSnapshot fw = _firewall.CheckStatus();
        State.FirewallTcpRuleExists = fw.TcpRuleExists;
        State.FirewallUdpRuleExists = fw.UdpRuleExists;
        State.FirewallStatusText = fw.SummaryText;
        State.NetworkProfileWarning = fw.ProfileWarningText;
        ShowFeedback("已刷新本机局域网 IP 与防火墙状态。");
    }

    [RelayCommand]
    private async Task AddFirewallRulesAsync()
    {
        int tcpPort = State.BoundPort > 0 ? State.BoundPort : _settings.SyncPort;
        int udpPort = _settings.UdpDiscoveryPort;

        var (_, _, message) = await _firewall.RunAddFirewallRulesElevatedAsync(tcpPort, udpPort, "Private");
        RefreshNetworkAndFirewall();
        ShowFeedback(message);
    }

    [RelayCommand]
    private async Task ClearEventLogAsync()
    {
        await _database.ClearSpikeEventsAsync();
        State.ClearSpikeEventsUi();
        ShowFeedback("已清空 SQLite 诊断事件日志。");
    }

    [RelayCommand]
    private void CopyDeviceId()
    {
        CopyTextToClipboard(State.DeviceId);
        ShowFeedback("已复制 Device ID 到剪贴板。");
    }

    public void CopyPingUrl(string ipAddress)
    {
        int port = State.BoundPort > 0 ? State.BoundPort : _settings.SyncPort;
        string url = $"http://{ipAddress}:{port}/api/v1/ping";
        CopyTextToClipboard(url);
        ShowFeedback($"已复制测试链接：{url}");
    }

    private static void CopyTextToClipboard(string text)
    {
        var dp = new DataPackage();
        dp.SetText(text);
        Clipboard.SetContent(dp);
    }

    private void ShowFeedback(string message)
    {
        State.RunOnUi(() =>
        {
            ActionFeedback = message;
            IsActionFeedbackOpen = true;
        });
    }
}
