using System.Collections.ObjectModel;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Diagnostics;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Sync;

namespace TodoAssistant.App.ViewModels;

public sealed record PairedDeviceDisplayItem(
    string DeviceId,
    string ShortDeviceId,
    string DeviceName,
    string PlatformDisplay,
    string PairedAtText,
    string LastSyncText);

public sealed partial class SettingsViewModel : ObservableObject
{
    private readonly AutostartService _autostart;
    private readonly SettingsStore _settingsStore;
    private readonly AppSettings _settings;
    private readonly FirewallService _firewall;
    private readonly AppDatabase _database;
    private readonly GlobalHotkeyService _hotkeyService;
    private readonly PairingSessionManager _pairingManager;
    private readonly LanSyncServerService _lanServer;
    private readonly ReminderOrchestratorService _orchestrator;

    private bool _suppressChanges;

    public DiagnosticsState Diagnostics { get; }
    public ObservableCollection<PairedDeviceDisplayItem> PairedDevices { get; } = [];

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
    public partial bool QuietHoursEnabled { get; set; }

    [ObservableProperty]
    public partial TimeSpan QuietHoursStartTime { get; set; }

    [ObservableProperty]
    public partial TimeSpan QuietHoursEndTime { get; set; }

    [ObservableProperty]
    public partial bool QuietHoursAllowAlarmBypass { get; set; }

    [ObservableProperty]
    public partial bool MissedSummaryEnabled { get; set; }

    [ObservableProperty]
    public partial TimeSpan MissedSummaryTime { get; set; }

    [ObservableProperty]
    public partial string QuietHoursWindowSummary { get; set; }

    [ObservableProperty]
    public partial string StatusMessage { get; set; }

    [ObservableProperty]
    public partial bool IsStatusOpen { get; set; }

    [ObservableProperty]
    public partial string PairingSuccessMessage { get; set; }

    [ObservableProperty]
    public partial bool IsPairingSuccessOpen { get; set; }

    [ObservableProperty]
    public partial bool HasPairedDevices { get; set; }

    [ObservableProperty]
    public partial bool HasNoPairedDevices { get; set; }

    [ObservableProperty]
    public partial string EffectivePortSummary { get; set; }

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
        DiagnosticsState diagnostics,
        PairingSessionManager pairingManager,
        LanSyncServerService lanServer,
        ReminderOrchestratorService orchestrator)
    {
        _autostart = autostart;
        _settingsStore = settingsStore;
        _settings = settings;
        _firewall = firewall;
        _database = database;
        _hotkeyService = hotkeyService;
        _pairingManager = pairingManager;
        _lanServer = lanServer;
        _orchestrator = orchestrator;
        Diagnostics = diagnostics;

        AutostartCommandPreview = string.Empty;
        HotkeyStatusText = hotkeyService.StatusText;
        QuietHoursWindowSummary = string.Empty;
        StatusMessage = string.Empty;
        PairingSuccessMessage = string.Empty;
        HasNoPairedDevices = true;
        EffectivePortSummary = string.Empty;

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

            QuietHoursEnabled = _settings.QuietHoursEnabled;
            QuietHoursStartTime = MinutesToTimeSpan(_settings.QuietHoursStartMinutes);
            QuietHoursEndTime = MinutesToTimeSpan(_settings.QuietHoursEndMinutes);
            QuietHoursAllowAlarmBypass = _settings.QuietHoursAllowAlarmBypass;
            MissedSummaryEnabled = _settings.MissedSummaryEnabled;
            MissedSummaryTime = MinutesToTimeSpan(_settings.MissedSummaryTimeMinutes);
            UpdateQuietHoursWindowSummary();

            int effectiveTcp = Diagnostics.BoundPort > 0 ? Diagnostics.BoundPort : _settings.SyncPort;
            EffectivePortSummary = $"TCP {effectiveTcp} · UDP {_settings.UdpDiscoveryPort}";
        }
        finally
        {
            _suppressChanges = false;
        }
    }

    public void SyncFromRegistry() => SyncFromState();

    public async Task LoadPairedDevicesAsync()
    {
        try
        {
            IReadOnlyList<SyncPeerRecord> peers = await _database.GetActiveSyncPeersAsync().ConfigureAwait(false);
            var items = peers.Select(ToDisplayItem).ToList();

            Diagnostics.RunOnUi(() =>
            {
                PairedDevices.Clear();
                foreach (PairedDeviceDisplayItem item in items)
                {
                    PairedDevices.Add(item);
                }

                HasPairedDevices = PairedDevices.Count > 0;
                HasNoPairedDevices = PairedDevices.Count == 0;
                Diagnostics.PairedPeerCount = PairedDevices.Count;

                int effectiveTcp = Diagnostics.BoundPort > 0 ? Diagnostics.BoundPort : _settings.SyncPort;
                EffectivePortSummary = $"TCP {effectiveTcp} · UDP {_settings.UdpDiscoveryPort}";
            });
        }
        catch (Exception ex)
        {
            Diagnostics.RunOnUi(() => ShowStatus($"加载已配对设备失败：{ex.Message}"));
        }
    }

    public PairingSession CreatePairingSession()
    {
        Diagnostics.RefreshLanAddresses();
        List<string> hosts = NetworkInfoHelper.GetActiveIpv4Addresses()
            .Select(a => a.IpAddress)
            .ToList();
        if (hosts.Count == 0)
        {
            hosts.Add("127.0.0.1");
        }

        int port = Diagnostics.BoundPort > 0 ? Diagnostics.BoundPort : _settings.SyncPort;
        return _pairingManager.CreateSession(_settings.DeviceId, _settings.DeviceName, hosts, port);
    }

    public void NotifyPeerPaired(SyncPeerRecord peer)
    {
        Diagnostics.RunOnUi(() =>
        {
            PairingSuccessMessage = $"已成功与「{peer.DeviceName}」完成配对！手机端将自动开始双向同步。";
            IsPairingSuccessOpen = true;
        });

        _ = LoadPairedDevicesAsync();
    }

    public async Task RemovePairedDeviceAsync(PairedDeviceDisplayItem item)
    {
        try
        {
            await _database.DeleteSyncPeerAsync(item.DeviceId).ConfigureAwait(false);
            await _lanServer.DisconnectPeerWebSocketsAsync(item.DeviceId).ConfigureAwait(false);

            try
            {
                SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                    category: "sync",
                    action: "peer_removed",
                    summary: $"已移除配对设备：{item.DeviceName}",
                    details: $"deviceId={item.DeviceId}").ConfigureAwait(false);
                Diagnostics.AddSpikeEvent(rec);
            }
            catch
            {
                // Ignore secondary logging failure.
            }

            await LoadPairedDevicesAsync().ConfigureAwait(false);
            Diagnostics.RunOnUi(() => ShowStatus($"已移除配对设备「{item.DeviceName}」，其同步连接已立即失效。"));
        }
        catch (Exception ex)
        {
            Diagnostics.RunOnUi(() => ShowStatus($"移除配对设备失败：{ex.Message}"));
        }
    }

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

    partial void OnQuietHoursEnabledChanged(bool value)
    {
        if (_suppressChanges) return;
        _settings.QuietHoursEnabled = value;
        _settingsStore.Save(_settings);
        UpdateQuietHoursWindowSummary();
        ShowStatus(value
            ? $"已开启免打扰时段（{FormatMinutes(_settings.QuietHoursStartMinutes)} – {FormatMinutes(_settings.QuietHoursEndMinutes)}）。"
            : "已关闭免打扰时段。");
    }

    partial void OnQuietHoursStartTimeChanged(TimeSpan value)
    {
        if (_suppressChanges) return;
        int minutes = TimeSpanToMinutes(value);
        if (_settings.QuietHoursStartMinutes == minutes) return;
        _settings.QuietHoursStartMinutes = minutes;
        _settingsStore.Save(_settings);
        UpdateQuietHoursWindowSummary();
        ShowStatus($"已保存免打扰开始时间：{FormatMinutes(minutes)}。");
    }

    partial void OnQuietHoursEndTimeChanged(TimeSpan value)
    {
        if (_suppressChanges) return;
        int minutes = TimeSpanToMinutes(value);
        if (_settings.QuietHoursEndMinutes == minutes) return;
        _settings.QuietHoursEndMinutes = minutes;
        _settingsStore.Save(_settings);
        UpdateQuietHoursWindowSummary();
        ShowStatus($"已保存免打扰结束时间：{FormatMinutes(minutes)}。");
    }

    partial void OnQuietHoursAllowAlarmBypassChanged(bool value)
    {
        if (_suppressChanges) return;
        _settings.QuietHoursAllowAlarmBypass = value;
        _settingsStore.Save(_settings);
        UpdateQuietHoursWindowSummary();
        ShowStatus(value
            ? "已允许强提醒（闹钟级）穿透免打扰时段。"
            : "免打扰时段内将静默包括强提醒在内的所有通知。");
    }

    partial void OnMissedSummaryEnabledChanged(bool value)
    {
        if (_suppressChanges) return;
        _settings.MissedSummaryEnabled = value;
        _settingsStore.Save(_settings);
        _orchestrator.RefreshDigestSchedule();
        ShowStatus(value
            ? $"已开启每日错过/未确认汇总（每日 {FormatMinutes(_settings.MissedSummaryTimeMinutes)} 推送）。"
            : "已关闭每日错过/未确认汇总。");
    }

    partial void OnMissedSummaryTimeChanged(TimeSpan value)
    {
        if (_suppressChanges) return;
        int minutes = TimeSpanToMinutes(value);
        if (_settings.MissedSummaryTimeMinutes == minutes) return;
        _settings.MissedSummaryTimeMinutes = minutes;
        _settingsStore.Save(_settings);
        _orchestrator.RefreshDigestSchedule();
        ShowStatus($"已保存每日汇总推送时间：{FormatMinutes(minutes)}。");
    }

    [RelayCommand]
    private async Task TriggerMissedSummaryTestAsync()
    {
        (_, _, string message) = await _orchestrator
            .TriggerMissedSummaryNowAsync(allowEmptyTest: true)
            .ConfigureAwait(false);
        Diagnostics.RunOnUi(() => ShowStatus(message));
    }

    [RelayCommand]
    private void OpenQuickAddTest()
    {
        App.ShowQuickAddGlobal();
    }

    [RelayCommand]
    private async Task RefreshSyncStatusAsync()
    {
        Diagnostics.RefreshLanAddresses();
        FirewallStatusSnapshot fw = await Task.Run(() => _firewall.CheckStatus()).ConfigureAwait(false);
        Diagnostics.RunOnUi(() =>
        {
            Diagnostics.FirewallTcpRuleExists = fw.TcpRuleExists;
            Diagnostics.FirewallUdpRuleExists = fw.UdpRuleExists;
            Diagnostics.FirewallStatusText = fw.SummaryText;
            Diagnostics.NetworkProfileWarning = fw.ProfileWarningText;
        });
        await LoadPairedDevicesAsync().ConfigureAwait(false);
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

    public void ShowStatus(string message)
    {
        StatusMessage = message;
        IsStatusOpen = true;
    }

    private void UpdateQuietHoursWindowSummary()
    {
        string start = FormatMinutes(_settings.QuietHoursStartMinutes);
        string end = FormatMinutes(_settings.QuietHoursEndMinutes);
        if (!_settings.QuietHoursEnabled)
        {
            QuietHoursWindowSummary = $"当前未开启免打扰（预设时段：{start} – {end}）";
        }
        else if (_settings.QuietHoursStartMinutes == _settings.QuietHoursEndMinutes)
        {
            QuietHoursWindowSummary = "开始与结束时间相同，免打扰时段不会生效，请设置不同时间。";
        }
        else
        {
            string nextDayPrefix = _settings.QuietHoursStartMinutes > _settings.QuietHoursEndMinutes ? "次日 " : string.Empty;
            string bypassText = _settings.QuietHoursAllowAlarmBypass ? "允许强提醒穿透" : "全部提醒均静默";
            QuietHoursWindowSummary = $"已生效：{start} – {nextDayPrefix}{end}（{bypassText}）";
        }
    }

    private static TimeSpan MinutesToTimeSpan(int minutes)
    {
        int clamped = Math.Clamp(minutes, 0, 1439);
        return new TimeSpan(clamped / 60, clamped % 60, 0);
    }

    private static int TimeSpanToMinutes(TimeSpan time) =>
        Math.Clamp(time.Hours * 60 + time.Minutes, 0, 1439);

    private static string FormatMinutes(int minutes)
    {
        int clamped = Math.Clamp(minutes, 0, 1439);
        return $"{clamped / 60:D2}:{clamped % 60:D2}";
    }

    private static PairedDeviceDisplayItem ToDisplayItem(SyncPeerRecord peer)
    {
        string shortId = peer.DeviceId.Length > 14
            ? $"{peer.DeviceId[..8]}…{peer.DeviceId[^4..]}"
            : peer.DeviceId;

        string platform = peer.Platform.ToLowerInvariant() switch
        {
            "android" => "Android",
            "windows" => "Windows",
            _ => peer.Platform
        };

        string pairedText = $"配对于 {DateTimeOffset.FromUnixTimeMilliseconds(peer.PairedAtMs).ToLocalTime():yyyy-MM-dd HH:mm}";
        string lastSyncText = peer.LastSyncAtMs.HasValue
            ? $"最近同步：{DateTimeOffset.FromUnixTimeMilliseconds(peer.LastSyncAtMs.Value).ToLocalTime():MM-dd HH:mm:ss}"
            : "尚未完成同步";

        return new PairedDeviceDisplayItem(
            DeviceId: peer.DeviceId,
            ShortDeviceId: shortId,
            DeviceName: peer.DeviceName,
            PlatformDisplay: platform,
            PairedAtText: pairedText,
            LastSyncText: lastSyncText);
    }
}
