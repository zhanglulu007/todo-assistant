using System.Collections.Specialized;
using System.Text;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using Microsoft.UI.Xaml.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.Views;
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
    public partial bool IsRefreshingNetwork { get; set; }

    [ObservableProperty]
    public partial bool HasHttpRequests { get; set; }

    [ObservableProperty]
    public partial bool HasNoHttpRequests { get; set; }

    [ObservableProperty]
    public partial bool HasSpikeEvents { get; set; }

    [ObservableProperty]
    public partial bool HasNoSpikeEvents { get; set; }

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

        UpdateEmptyStates();
        State.HttpRequests.CollectionChanged += OnCollectionsChanged;
        State.SpikeEvents.CollectionChanged += OnCollectionsChanged;
    }

    public void DetachCollectionHandlers()
    {
        State.HttpRequests.CollectionChanged -= OnCollectionsChanged;
        State.SpikeEvents.CollectionChanged -= OnCollectionsChanged;
    }

    private void OnCollectionsChanged(object? sender, NotifyCollectionChangedEventArgs e)
    {
        State.RunOnUi(UpdateEmptyStates);
    }

    private void UpdateEmptyStates()
    {
        HasHttpRequests = State.HttpRequests.Count > 0;
        HasNoHttpRequests = !HasHttpRequests;
        HasSpikeEvents = State.SpikeEvents.Count > 0;
        HasNoSpikeEvents = !HasSpikeEvents;
    }

    [RelayCommand]
    private async Task SendImmediateToastAsync()
    {
        var (ok, reminderId, message) = await _notifications.SendTestReminderAsync();
        MainWindow.ShowGlobalBanner(
            ok ? $"已发送测试提醒（ID: {reminderId[..8]}…）" : $"发送失败：{message}",
            severity: ok ? InfoBarSeverity.Success : InfoBarSeverity.Error);
    }

    [RelayCommand]
    private async Task ScheduleTenSecondToastAsync()
    {
        var reminder = await _notifications.ScheduleTestReminderInSecondsAsync(10);
        MainWindow.ShowGlobalBanner(
            $"已安排 10 秒后提醒（{reminder.DueAtUtc.ToLocalTime():HH:mm:ss}）",
            severity: InfoBarSeverity.Success);
    }

    [RelayCommand]
    public async Task RefreshNetworkAndFirewallAsync()
    {
        if (IsRefreshingNetwork) return;

        IsRefreshingNetwork = true;
        try
        {
            FirewallStatusSnapshot fw = await Task.Run(() =>
            {
                State.RefreshLanAddresses();
                return _firewall.CheckStatus();
            }).ConfigureAwait(false);

            State.RunOnUi(() =>
            {
                State.FirewallTcpRuleExists = fw.TcpRuleExists;
                State.FirewallUdpRuleExists = fw.UdpRuleExists;
                State.FirewallStatusText = fw.SummaryText;
                State.NetworkProfileWarning = fw.ProfileWarningText;
            });

            MainWindow.ShowGlobalBanner("已刷新局域网地址与防火墙状态。", severity: InfoBarSeverity.Success);
        }
        finally
        {
            State.RunOnUi(() => IsRefreshingNetwork = false);
        }
    }

    [RelayCommand]
    private async Task AddFirewallRulesAsync()
    {
        int tcpPort = State.BoundPort > 0 ? State.BoundPort : _settings.SyncPort;
        int udpPort = _settings.UdpDiscoveryPort;

        var (_, _, message) = await _firewall.RunAddFirewallRulesElevatedAsync(tcpPort, udpPort, "Private");
        await RefreshNetworkAndFirewallAsync();
        MainWindow.ShowGlobalBanner(message);
    }

    public async Task ClearEventLogAsync()
    {
        await _database.ClearSpikeEventsAsync();
        State.ClearSpikeEventsUi();
        MainWindow.ShowGlobalBanner("已清空本地事件日志。");
    }

    [RelayCommand]
    private void CopyDeviceId()
    {
        CopyTextToClipboard(State.DeviceId);
        MainWindow.ShowGlobalBanner("已复制设备 ID 到剪贴板。", severity: InfoBarSeverity.Success);
    }

    [RelayCommand]
    private void CopyDiagnosticSummary()
    {
        var sb = new StringBuilder();
        sb.AppendLine("=== TodoAssistant Windows 系统诊断摘要 ===");
        sb.AppendLine($"应用版本: {State.AppVersion}");
        sb.AppendLine($"时间: {DateTimeOffset.Now:yyyy-MM-dd HH:mm:ss zzz}");
        sb.AppendLine($"设备名称: {State.DeviceName}");
        sb.AppendLine($"设备 ID: {State.DeviceId}");
        sb.AppendLine($"数据库: {State.DatabasePath} (Journal={State.DatabaseJournalMode})");
        sb.AppendLine($"通知服务: {(State.ToastRegistered ? "已注册" : "未注册")} | {State.ToastStatusText}");
        sb.AppendLine($"待触发提醒数: {State.PendingReminderCount}");
        sb.AppendLine($"电源事件: {State.LastPowerEventText}");
        sb.AppendLine($"局域网同步服务: {(State.ServerRunning ? "运行中" : "未运行")} (Port={State.BoundPort}) | {State.ServerStatusText}");
        sb.AppendLine($"mDNS 广播: {(State.MdnsRegistered ? "正常" : "异常")} ({State.MdnsBackend}) | {State.MdnsStatusText}");
        sb.AppendLine($"UDP 发现: {State.UdpDiscoveryStatusText}");
        sb.AppendLine($"防火墙规则: TCP={(State.FirewallTcpRuleExists ? "已放行" : "缺失")}, UDP={(State.FirewallUdpRuleExists ? "已放行" : "缺失")} | {State.FirewallStatusText}");
        sb.AppendLine($"局域网 IP: {State.LanAddressesSummary}");
        sb.AppendLine($"已配对设备: {State.PairedPeerCount} | 实时 WS 连接: {State.ConnectedWsClientCount}");
        sb.AppendLine($"最近同步: {State.LastSyncSummary}");
        if (!string.IsNullOrWhiteSpace(State.NetworkProfileWarning))
        {
            sb.AppendLine($"网络提示: {State.NetworkProfileWarning}");
        }

        CopyTextToClipboard(sb.ToString());
        MainWindow.ShowGlobalBanner("已复制完整系统诊断摘要到剪贴板。", severity: InfoBarSeverity.Success);
    }

    public void CopyPingUrl(string ipAddress)
    {
        int port = State.BoundPort > 0 ? State.BoundPort : _settings.SyncPort;
        string url = $"http://{ipAddress}:{port}/api/v1/ping";
        CopyTextToClipboard(url);
        MainWindow.ShowGlobalBanner($"已复制测试链接：{url}", severity: InfoBarSeverity.Success);
    }

    private static void CopyTextToClipboard(string text)
    {
        var dp = new DataPackage();
        dp.SetText(text);
        Clipboard.SetContent(dp);
    }
}
