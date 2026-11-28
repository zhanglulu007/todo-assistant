using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.App.ViewModels;

public sealed partial class SettingsViewModel : ObservableObject
{
    private readonly AutostartService _autostart;
    private readonly SettingsStore _settingsStore;
    private readonly AppSettings _settings;
    private readonly FirewallService _firewall;
    private readonly AppDatabase _database;

    private bool _suppressAutostartChange;

    public DiagnosticsState Diagnostics { get; }

    [ObservableProperty]
    public partial bool StartWithWindows { get; set; }

    [ObservableProperty]
    public partial string AutostartCommandPreview { get; set; }

    [ObservableProperty]
    public partial string StatusMessage { get; set; }

    [ObservableProperty]
    public partial bool IsStatusOpen { get; set; }

    public int SyncPort => _settings.SyncPort;
    public int UdpDiscoveryPort => _settings.UdpDiscoveryPort;

    public SettingsViewModel(
        AutostartService autostart,
        SettingsStore settingsStore,
        AppSettings settings,
        FirewallService firewall,
        AppDatabase database,
        DiagnosticsState diagnostics)
    {
        _autostart = autostart;
        _settingsStore = settingsStore;
        _settings = settings;
        _firewall = firewall;
        _database = database;
        Diagnostics = diagnostics;

        AutostartCommandPreview = string.Empty;
        StatusMessage = string.Empty;

        SyncFromRegistry();
    }

    public void SyncFromRegistry()
    {
        _suppressAutostartChange = true;
        try
        {
            bool enabled = _autostart.IsEnabled();
            StartWithWindows = enabled;
            AutostartCommandPreview = _autostart.GetCurrentCommand() ?? "未注册开机自启项";
        }
        finally
        {
            _suppressAutostartChange = false;
        }
    }

    partial void OnStartWithWindowsChanged(bool value)
    {
        if (_suppressAutostartChange)
        {
            return;
        }

        try
        {
            _autostart.SetEnabled(value);
            _settings.StartWithWindows = value;
            _settingsStore.Save(_settings);

            AutostartCommandPreview = _autostart.GetCurrentCommand() ?? "未注册开机自启项";
            StatusMessage = value
                ? "已开启开机自启动（将使用 --background 参数静默常驻托盘）。"
                : "已关闭开机自启动。";
            IsStatusOpen = true;

            _ = Task.Run(async () =>
            {
                SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                    category: "settings",
                    action: value ? "autostart_enabled" : "autostart_disabled",
                    summary: value ? "已启用开机自启动" : "已禁用开机自启动",
                    details: AutostartCommandPreview);
                Diagnostics.AddSpikeEvent(rec);
            });
        }
        catch (Exception ex)
        {
            StatusMessage = $"更新开机自启动失败：{ex.Message}";
            IsStatusOpen = true;
            SyncFromRegistry();
        }
    }

    [RelayCommand]
    private async Task AddFirewallRulesAsync()
    {
        int tcpPort = Diagnostics.BoundPort > 0 ? Diagnostics.BoundPort : _settings.SyncPort;
        var (_, _, message) = await _firewall.RunAddFirewallRulesElevatedAsync(tcpPort, _settings.UdpDiscoveryPort, "Private");

        FirewallStatusSnapshot fw = _firewall.CheckStatus();
        Diagnostics.RunOnUi(() =>
        {
            Diagnostics.FirewallTcpRuleExists = fw.TcpRuleExists;
            Diagnostics.FirewallUdpRuleExists = fw.UdpRuleExists;
            Diagnostics.FirewallStatusText = fw.SummaryText;
            Diagnostics.NetworkProfileWarning = fw.ProfileWarningText;
            StatusMessage = message;
            IsStatusOpen = true;
        });
    }
}
