using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.App.ViewModels;

public sealed partial class SettingsViewModel : ObservableObject
{
    private readonly AutostartService _autostart;
    private readonly SettingsStore _settingsStore;
    private readonly AppSettings _settings;
    private readonly FirewallService _firewall;
    private readonly AppDatabase _database;
    private readonly GlobalHotkeyService _hotkeyService;

    private bool _suppressChanges;

    public DiagnosticsState Diagnostics { get; }

    [ObservableProperty]
    public partial bool StartWithWindows { get; set; }

    [ObservableProperty]
    public partial string AutostartCommandPreview { get; set; }

    [ObservableProperty]
    public partial bool QuickAddHotkeyEnabled { get; set; }

    [ObservableProperty]
    public partial string HotkeyStatusText { get; set; }

    [ObservableProperty]
    public partial int DefaultAckModeIndex { get; set; } // 0=notify, 1=confirm, 2=alarm

    [ObservableProperty]
    public partial double DefaultNagIntervalMinutes { get; set; }

    [ObservableProperty]
    public partial double DefaultNagMaxCount { get; set; }

    [ObservableProperty]
    public partial int DefaultCalendarModeIndex { get; set; } // 0=off, 1=display, 2=remind

    [ObservableProperty]
    public partial string StatusMessage { get; set; }

    [ObservableProperty]
    public partial bool IsStatusOpen { get; set; }

    public int SyncPort => _settings.SyncPort;
    public int UdpDiscoveryPort => _settings.UdpDiscoveryPort;
    public string HotkeyDisplayText => _hotkeyService.ShortcutDisplayText;

    public SettingsViewModel(
        AutostartService autostart,
        SettingsStore settingsStore,
        AppSettings settings,
        FirewallService firewall,
        AppDatabase database,
        GlobalHotkeyService hotkeyService,
        DiagnosticsState diagnostics)
    {
        _autostart = autostart;
        _settingsStore = settingsStore;
        _settings = settings;
        _firewall = firewall;
        _database = database;
        _hotkeyService = hotkeyService;
        Diagnostics = diagnostics;

        AutostartCommandPreview = string.Empty;
        HotkeyStatusText = hotkeyService.StatusText;
        StatusMessage = string.Empty;

        SyncFromState();
    }

    public void SyncFromState()
    {
        _suppressChanges = true;
        try
        {
            StartWithWindows = _autostart.IsEnabled();
            AutostartCommandPreview = _autostart.GetCurrentCommand() ?? "未注册开机自启项";

            QuickAddHotkeyEnabled = _settings.QuickAddHotkeyEnabled;
            HotkeyStatusText = _hotkeyService.StatusText;

            DefaultAckModeIndex = EnumWireExtensions.ParseAckMode(_settings.DefaultAckMode) switch
            {
                AckMode.Confirm => 1,
                AckMode.Alarm => 2,
                _ => 0
            };
            DefaultNagIntervalMinutes = _settings.DefaultNagIntervalMinutes;
            DefaultNagMaxCount = _settings.DefaultNagMaxCount;
            DefaultCalendarModeIndex = EnumWireExtensions.ParseCalendarMode(_settings.DefaultCalendarMode) switch
            {
                CalendarMode.Off => 0,
                CalendarMode.Remind => 2,
                _ => 1
            };
        }
        finally
        {
            _suppressChanges = false;
        }
    }

    public void SyncFromRegistry() => SyncFromState();

    partial void OnStartWithWindowsChanged(bool value)
    {
        if (_suppressChanges)
        {
            return;
        }

        try
        {
            _autostart.SetEnabled(value);
            _settings.StartWithWindows = value;
            _settingsStore.Save(_settings);

            AutostartCommandPreview = _autostart.GetCurrentCommand() ?? "未注册开机自启项";
            ShowStatus(value
                ? "已开启开机自启动（将使用 --background 参数静默常驻托盘）。"
                : "已关闭开机自启动。");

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
            ShowStatus($"更新开机自启动失败：{ex.Message}");
            SyncFromState();
        }
    }

    partial void OnQuickAddHotkeyEnabledChanged(bool value)
    {
        if (_suppressChanges)
        {
            return;
        }

        _settings.QuickAddHotkeyEnabled = value;
        _settingsStore.Save(_settings);

        bool ok = _hotkeyService.SetEnabled(value);
        HotkeyStatusText = _hotkeyService.StatusText;
        ShowStatus(value
            ? (ok ? $"已开启全局快捷键 {_hotkeyService.ShortcutDisplayText}。" : _hotkeyService.StatusText)
            : "已关闭全局快速添加快捷键。");
    }

    partial void OnDefaultAckModeIndexChanged(int value)
    {
        if (_suppressChanges) return;
        AckMode mode = value switch
        {
            1 => AckMode.Confirm,
            2 => AckMode.Alarm,
            _ => AckMode.Notify
        };
        _settings.DefaultAckMode = mode.ToWireString();
        _settingsStore.Save(_settings);
        ShowStatus($"已保存默认提醒确认模式：{mode.ToDisplayName()}。");
    }

    partial void OnDefaultNagIntervalMinutesChanged(double value)
    {
        if (_suppressChanges || double.IsNaN(value)) return;
        int minutes = Math.Clamp((int)Math.Round(value), 1, 240);
        if (_settings.DefaultNagIntervalMinutes == minutes) return;
        _settings.DefaultNagIntervalMinutes = minutes;
        _settingsStore.Save(_settings);
        ShowStatus($"已保存默认重复提醒间隔：{minutes} 分钟。");
    }

    partial void OnDefaultNagMaxCountChanged(double value)
    {
        if (_suppressChanges || double.IsNaN(value)) return;
        int count = Math.Clamp((int)Math.Round(value), 0, 100);
        if (_settings.DefaultNagMaxCount == count) return;
        _settings.DefaultNagMaxCount = count;
        _settingsStore.Save(_settings);
        ShowStatus(count == 0
            ? "已保存默认最大重复提醒次数：不限次数（按宽限期控制）。"
            : $"已保存默认最大重复提醒次数：{count} 次。");
    }

    partial void OnDefaultCalendarModeIndexChanged(int value)
    {
        if (_suppressChanges) return;
        CalendarMode mode = value switch
        {
            0 => CalendarMode.Off,
            2 => CalendarMode.Remind,
            _ => CalendarMode.Display
        };
        _settings.DefaultCalendarMode = mode.ToWireString();
        _settingsStore.Save(_settings);
        ShowStatus($"已保存默认日历同步模式：{mode.ToDisplayName()}（M3 同步时生效）。");
    }

    [RelayCommand]
    private void OpenQuickAddTest()
    {
        App.ShowQuickAddGlobal();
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

    private void ShowStatus(string message)
    {
        StatusMessage = message;
        IsStatusOpen = true;
    }
}
