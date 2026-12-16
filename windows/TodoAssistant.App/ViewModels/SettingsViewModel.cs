using System.Collections.ObjectModel;
using System.Diagnostics;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Xaml.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.Views;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Diagnostics;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Sync;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.ViewModels;

public sealed record ExtraQuietWindowDisplayItem(
    int Index,
    int StartMinutes,
    int EndMinutes,
    string DisplayText);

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
    private readonly AiAssistantService _aiService;
    private readonly BackupAndSnapshotService _backupService;
    private readonly UpdateCheckService _updateService;

    private bool _suppressChanges;
    private Timer? _debounceSaveTimer;
    private readonly Lock _debounceLock = new();
    private string? _pendingDebounceMessage;
    private bool _pendingRefreshDigest;
    private bool _hasPendingDebouncedSave;

    public bool HasPendingLocalSave => _hasPendingDebouncedSave;

    public DiagnosticsState Diagnostics { get; }
    public ObservableCollection<PairedDeviceDisplayItem> PairedDevices { get; } = [];
    public ObservableCollection<ExtraQuietWindowDisplayItem> ExtraQuietWindows { get; } = [];
    public IReadOnlyList<string> AlarmLoopSoundLabels { get; } =
        ToastPayloadBuilder.AlarmLoopSoundOptions.Select(o => o.DisplayName).ToList();

    // General
    [ObservableProperty]
    public partial string ThemeMode { get; set; }

    [ObservableProperty]
    public partial bool StartWithWindows { get; set; }

    [ObservableProperty]
    public partial bool AutostartDisabledBySystem { get; set; }

    [ObservableProperty]
    public partial string AutostartCommandPreview { get; set; }

    [ObservableProperty]
    public partial int CloseWindowBehaviorIndex { get; set; } // 0=tray, 1=exit

    [ObservableProperty]
    public partial bool QuickAddHotkeyEnabled { get; set; }

    [ObservableProperty]
    public partial string QuickAddHotkeySpec { get; set; }

    [ObservableProperty]
    public partial string HotkeyStatusText { get; set; }

    [ObservableProperty]
    public partial bool ExperimentalDetailPane { get; set; }

    [ObservableProperty]
    public partial bool ExperimentalTrayPanel { get; set; }

    // Reminders & Defaults (F-30 / N-02)
    [ObservableProperty]
    public partial int DefaultAckModeIndex { get; set; } // 0=notify, 1=confirm, 2=alarm

    [ObservableProperty]
    public partial int TimerDefaultAckModeIndex { get; set; } // 0=notify, 1=confirm, 2=alarm

    [ObservableProperty]
    public partial int QuickAddDefaultPresetIndex { get; set; } // 0=1h, 1=tonight, 2=tomorrow, 3=weekend, 4=inbox

    [ObservableProperty]
    public partial bool DefaultLead3Days { get; set; }

    [ObservableProperty]
    public partial bool DefaultLead1Day { get; set; }

    [ObservableProperty]
    public partial bool DefaultLead2Hours { get; set; }

    [ObservableProperty]
    public partial bool DefaultLead30Min { get; set; }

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
    public partial bool HasExtraQuietWindows { get; set; }

    [ObservableProperty]
    public partial int AlarmLoopSoundIndex { get; set; }

    [ObservableProperty]
    public partial double AlarmRingDurationSeconds { get; set; }

    [ObservableProperty]
    public partial bool PrivacyHideToastTitle { get; set; }

    // Backup, Calendar ICS & Updates (F-14 / F-16 / F-17)
    [ObservableProperty]
    public partial string SnapshotSummaryText { get; set; }

    [ObservableProperty]
    public partial bool CalendarSubscriptionEnabled { get; set; }

    [ObservableProperty]
    public partial string CalendarSubscriptionUrl { get; set; }

    [ObservableProperty]
    public partial bool CheckUpdatesEnabled { get; set; }

    [ObservableProperty]
    public partial bool IsCheckingUpdates { get; set; }

    [ObservableProperty]
    public partial string UpdateStatusText { get; set; }

    [ObservableProperty]
    public partial bool HasAvailableUpdate { get; set; }

    [ObservableProperty]
    public partial string AvailableUpdateTag { get; set; }

    [ObservableProperty]
    public partial string AvailableUpdateNotes { get; set; }

    // Sync
    [ObservableProperty]
    public partial bool HasPairedDevices { get; set; }

    [ObservableProperty]
    public partial bool HasNoPairedDevices { get; set; }

    [ObservableProperty]
    public partial string EffectivePortSummary { get; set; }

    // AI & Voice
    [ObservableProperty]
    public partial string LlmBaseUrl { get; set; }

    [ObservableProperty]
    public partial string LlmModel { get; set; }

    [ObservableProperty]
    public partial int LlmModelPresetIndex { get; set; }

    [ObservableProperty]
    public partial bool HasLlmApiKey { get; set; }

    [ObservableProperty]
    public partial string LlmApiKeyStatusText { get; set; }

    [ObservableProperty]
    public partial string LlmApiKeyBadgeTone { get; set; }

    [ObservableProperty]
    public partial int AsrProviderIndex { get; set; }

    [ObservableProperty]
    public partial bool IsOpenAiAsrSelected { get; set; }

    [ObservableProperty]
    public partial string AsrBaseUrl { get; set; }

    [ObservableProperty]
    public partial string AsrModel { get; set; }

    [ObservableProperty]
    public partial bool HasAsrApiKey { get; set; }

    [ObservableProperty]
    public partial string AsrApiKeyStatusText { get; set; }

    [ObservableProperty]
    public partial string AsrApiKeyBadgeTone { get; set; }

    [ObservableProperty]
    public partial bool PreferOfflineAiParser { get; set; }

    [ObservableProperty]
    public partial bool IsTestingLlmConnection { get; set; }

    [ObservableProperty]
    public partial string LlmTestResultText { get; set; }

    [ObservableProperty]
    public partial bool HasLlmTestResult { get; set; }

    public int SyncPort => _settings.SyncPort;
    public int UdpDiscoveryPort => _settings.UdpDiscoveryPort;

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
        ReminderOrchestratorService orchestrator,
        AiAssistantService aiService,
        BackupAndSnapshotService backupService,
        UpdateCheckService updateService)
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
        _aiService = aiService;
        _backupService = backupService;
        _updateService = updateService;
        Diagnostics = diagnostics;

        ThemeMode = "system";
        AutostartCommandPreview = string.Empty;
        QuickAddHotkeySpec = HotkeySpec.Default.ToCanonicalString();
        HotkeyStatusText = hotkeyService.StatusText;
        QuietHoursWindowSummary = string.Empty;
        SnapshotSummaryText = "尚未创建自动快照";
        CalendarSubscriptionUrl = string.Empty;
        UpdateStatusText = _updateService.StatusText;
        AvailableUpdateTag = string.Empty;
        AvailableUpdateNotes = string.Empty;
        HasNoPairedDevices = true;
        EffectivePortSummary = string.Empty;

        _updateService.StateChanged += (_, _) => Diagnostics.RunOnUi(SyncUpdateState);

        LlmBaseUrl = string.Empty;
        LlmModel = string.Empty;
        LlmApiKeyStatusText = string.Empty;
        LlmApiKeyBadgeTone = "Neutral";
        AsrBaseUrl = string.Empty;
        AsrModel = string.Empty;
        AsrApiKeyStatusText = string.Empty;
        AsrApiKeyBadgeTone = "Neutral";
        LlmTestResultText = string.Empty;

        SyncFromState();
    }

    public void SyncFromState(bool skipTextFields = false)
    {
        _suppressChanges = true;
        try
        {
            ThemeMode = string.IsNullOrWhiteSpace(_settings.ThemeMode) ? "system" : _settings.ThemeMode;
            AutostartState autostartState = _autostart.GetState();
            StartWithWindows = autostartState == AutostartState.Enabled;
            AutostartDisabledBySystem = autostartState == AutostartState.DisabledBySystem;
            AutostartCommandPreview = autostartState == AutostartState.DisabledBySystem
                ? $"已被 Windows 系统禁用（当前注册项：{_autostart.GetCurrentCommand()}）"
                : (_autostart.GetCurrentCommand() ?? "未注册开机自启项");

            CloseWindowBehaviorIndex = string.Equals(_settings.CloseWindowBehavior, "exit", StringComparison.OrdinalIgnoreCase) ? 1 : 0;
            QuickAddHotkeyEnabled = _settings.QuickAddHotkeyEnabled;
            QuickAddHotkeySpec = _settings.QuickAddHotkey;
            HotkeyStatusText = _hotkeyService.StatusText;
            ExperimentalDetailPane = _settings.ExperimentalDetailPane;
            ExperimentalTrayPanel = _settings.ExperimentalTrayPanel;

            DefaultAckModeIndex = AckModeToIndex(EnumWireExtensions.ParseAckMode(_settings.DefaultAckMode));
            TimerDefaultAckModeIndex = AckModeToIndex(EnumWireExtensions.ParseAckMode(_settings.TimerDefaultAckMode));
            QuickAddDefaultPresetIndex = (_settings.QuickAddDefaultPreset?.Trim().ToLowerInvariant()) switch
            {
                DefaultScheduleCalculator.PresetTonight => 1,
                DefaultScheduleCalculator.PresetTomorrow => 2,
                DefaultScheduleCalculator.PresetWeekend => 3,
                DefaultScheduleCalculator.PresetInbox => 4,
                _ => 0
            };

            HashSet<int> leads = _settings.GetDefaultLeadReminders().ToHashSet();
            DefaultLead3Days = leads.Contains(4320);
            DefaultLead1Day = leads.Contains(1440);
            DefaultLead2Hours = leads.Contains(120);
            DefaultLead30Min = leads.Contains(30);

            if (!skipTextFields)
            {
                DefaultNagIntervalMinutes = _settings.DefaultNagIntervalMinutes;
                DefaultNagMaxCount = _settings.DefaultNagMaxCount;
            }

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

            int soundIdx = Array.FindIndex(
                ToastPayloadBuilder.AlarmLoopSoundOptions,
                o => string.Equals(o.Key, _settings.AlarmLoopSound, StringComparison.OrdinalIgnoreCase));
            AlarmLoopSoundIndex = soundIdx >= 0 ? soundIdx : 0;
            if (!skipTextFields)
            {
                AlarmRingDurationSeconds = _settings.AlarmRingDurationSeconds;
            }

            PrivacyHideToastTitle = _settings.PrivacyHideToastTitle;
            CheckUpdatesEnabled = _settings.CheckUpdatesEnabled;
            CalendarSubscriptionEnabled = _settings.CalendarSubscriptionEnabled;
            UpdateCalendarSubscriptionUrl();

            MissedSummaryEnabled = _settings.MissedSummaryEnabled;
            MissedSummaryTime = MinutesToTimeSpan(_settings.MissedSummaryTimeMinutes);
            SyncExtraQuietWindows();
            UpdateQuietHoursWindowSummary();
            RefreshSnapshotSummary();
            SyncUpdateState();

            int effectiveTcp = Diagnostics.BoundPort > 0 ? Diagnostics.BoundPort : _settings.SyncPort;
            EffectivePortSummary = $"TCP {effectiveTcp} · UDP {_settings.UdpDiscoveryPort}";

            if (!skipTextFields)
            {
                LlmBaseUrl = string.IsNullOrWhiteSpace(_settings.LlmBaseUrl) ? "https://api.deepseek.com" : _settings.LlmBaseUrl;
                LlmModel = string.IsNullOrWhiteSpace(_settings.LlmModel) ? "deepseek-flash" : _settings.LlmModel;
                LlmModelPresetIndex = LlmModel switch
                {
                    "deepseek-flash" => 0,
                    "deepseek-v4-pro" => 1,
                    "deepseek-chat" => 2,
                    _ => 3
                };
                AsrBaseUrl = _settings.AsrBaseUrl ?? string.Empty;
                AsrModel = _settings.AsrModel ?? string.Empty;
            }

            AsrProvider provider = AiEnumExtensions.ParseAsrProvider(_settings.AsrProvider);
            AsrProviderIndex = provider switch
            {
                AsrProvider.DeepSeek => 0,
                AsrProvider.OpenAiCompatible => 1,
                _ => 2
            };
            IsOpenAiAsrSelected = provider == AsrProvider.OpenAiCompatible;
            PreferOfflineAiParser = _settings.PreferOfflineAiParser;

            RefreshSecretBadges();
        }
        finally
        {
            _suppressChanges = false;
        }
    }

    public void SetThemeMode(string mode)
    {
        string normalized = (mode?.Trim().ToLowerInvariant()) switch
        {
            "light" => "light",
            "dark" => "dark",
            _ => "system"
        };

        if (string.Equals(_settings.ThemeMode, normalized, StringComparison.Ordinal))
        {
            ThemeMode = normalized;
            return;
        }

        ThemeMode = normalized;
        _settings.ThemeMode = normalized;
        _settingsStore.Save(_settings);
        App.ApplyThemeToWindows(normalized);

        string label = normalized switch
        {
            "light" => "浅色模式",
            "dark" => "深色模式",
            _ => "跟随系统"
        };
        ShowStatus($"外观主题已切换为「{label}」。", InfoBarSeverity.Success);
    }

    public bool UpdateGlobalHotkey(HotkeySpec spec)
    {
        (bool ok, string message) = _hotkeyService.TryUpdateSpec(spec);
        HotkeyStatusText = _hotkeyService.StatusText;
        if (ok)
        {
            _settings.QuickAddHotkey = spec.ToCanonicalString();
            QuickAddHotkeySpec = _settings.QuickAddHotkey;
            _settingsStore.Save(_settings);
            NotifyHotkeyHintUpdated();
            ShowStatus(message, InfoBarSeverity.Success);
        }
        else
        {
            QuickAddHotkeySpec = _settings.QuickAddHotkey;
            ShowStatus(message, InfoBarSeverity.Warning, title: "快捷键冲突");
        }

        return ok;
    }

    private void NotifyHotkeyHintUpdated()
    {
        string? hint = _hotkeyService.ActiveHintOrNull;
        App.MainWindowInstance?.UpdateHotkeyHint(hint);
        try
        {
            TrayIconService tray = App.Services.GetRequiredService<TrayIconService>();
            tray.UpdateHotkeyHint(hint);
        }
        catch
        {
            // Ignore when tray service is inactive (--no-tray).
        }
    }

    public async Task LoadPairedDevicesAsync()
    {
        try
        {
            IReadOnlyList<SyncPeerRecord> peers = await _database.GetActiveSyncPeersAsync().ConfigureAwait(false);
            var items = peers.Select(ToDisplayItem).ToList();

            Diagnostics.RunOnUi(() =>
            {
                PairedDevices.Clear();
                foreach (PairedDeviceDisplayItem item in items) PairedDevices.Add(item);

                HasPairedDevices = PairedDevices.Count > 0;
                HasNoPairedDevices = PairedDevices.Count == 0;
                Diagnostics.PairedPeerCount = PairedDevices.Count;

                int effectiveTcp = Diagnostics.BoundPort > 0 ? Diagnostics.BoundPort : _settings.SyncPort;
                EffectivePortSummary = $"TCP {effectiveTcp} · UDP {_settings.UdpDiscoveryPort}";
            });
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "加载已配对设备");
            MainWindow.ShowErrorBanner(err.FriendlyMessage, technicalDetails: err.TechnicalDetails);
        }
    }

    public PairingSession CreatePairingSession()
    {
        Diagnostics.RefreshLanAddresses();
        List<string> hosts = NetworkInfoHelper.GetActiveIpv4Addresses().Select(a => a.IpAddress).ToList();
        if (hosts.Count == 0) hosts.Add("127.0.0.1");

        int port = Diagnostics.BoundPort > 0 ? Diagnostics.BoundPort : _settings.SyncPort;
        return _pairingManager.CreateSession(_settings.DeviceId, _settings.DeviceName, hosts, port);
    }

    public void NotifyPeerPaired(SyncPeerRecord peer)
    {
        ShowStatus(
            $"已成功与「{peer.DeviceName}」完成配对，手机端将自动开始双向同步。",
            InfoBarSeverity.Success,
            title: "配对成功");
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
            ShowStatus($"已移除配对设备「{item.DeviceName}」，其同步连接已立即失效。");
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "移除配对设备");
            MainWindow.ShowErrorBanner(err.FriendlyMessage, technicalDetails: err.TechnicalDetails);
        }
    }

    // =========================================================================
    // Property Change Handlers
    // =========================================================================

    partial void OnStartWithWindowsChanged(bool value)
    {
        if (_suppressChanges) return;

        try
        {
            _autostart.SetEnabled(value);
            _settings.StartWithWindows = value;
            _settingsStore.Save(_settings);

            AutostartCommandPreview = _autostart.GetCurrentCommand() ?? "未注册开机自启项";
            ShowStatus(value
                ? "已开启开机自启动（登录后将静默常驻系统托盘）。"
                : "已关闭开机自启动。", InfoBarSeverity.Success);
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "更新开机自启动");
            MainWindow.ShowErrorBanner(err.FriendlyMessage, technicalDetails: err.TechnicalDetails);
            SyncFromState();
        }
    }

    partial void OnCloseWindowBehaviorIndexChanged(int value)
    {
        if (_suppressChanges) return;
        _settings.CloseWindowBehavior = value == 1 ? "exit" : "tray";
        _settingsStore.Save(_settings);
        ShowStatus(value == 1 ? "点击关闭按钮时将直接退出应用。" : "点击关闭按钮时将最小化到系统托盘。");
    }

    partial void OnQuickAddHotkeyEnabledChanged(bool value)
    {
        if (_suppressChanges) return;

        _settings.QuickAddHotkeyEnabled = value;
        _settingsStore.Save(_settings);

        bool ok = _hotkeyService.SetEnabled(value);
        HotkeyStatusText = _hotkeyService.StatusText;
        NotifyHotkeyHintUpdated();
        ShowStatus(value
            ? (ok ? $"已开启全局速记快捷键 {_hotkeyService.ShortcutDisplayText}。" : _hotkeyService.StatusText)
            : "已关闭全局速记快捷键。");
    }

    partial void OnExperimentalDetailPaneChanged(bool value)
    {
        if (_suppressChanges) return;
        _settings.ExperimentalDetailPane = value;
        _settingsStore.Save(_settings);
        ShowStatus(value ? "已启用宽窗右侧详情面板。" : "已切换为弹窗查看任务详情。");
    }

    partial void OnExperimentalTrayPanelChanged(bool value)
    {
        if (_suppressChanges) return;
        _settings.ExperimentalTrayPanel = value;
        _settingsStore.Save(_settings);
        ShowStatus(value ? "左键点击系统托盘将打开迷你待办面板。" : "左键点击系统托盘将直接打开主窗口。");
    }

    partial void OnAlarmLoopSoundIndexChanged(int value)
    {
        if (_suppressChanges) return;
        int idx = Math.Clamp(value, 0, ToastPayloadBuilder.AlarmLoopSoundOptions.Length - 1);
        (string key, string label) = ToastPayloadBuilder.AlarmLoopSoundOptions[idx];
        _settings.AlarmLoopSound = key;
        _settingsStore.Save(_settings);
        ShowStatus($"已保存强提醒铃声：{label}。");
    }

    partial void OnAlarmRingDurationSecondsChanged(double value)
    {
        if (_suppressChanges || double.IsNaN(value)) return;
        int sec = Math.Clamp((int)Math.Round(value), 5, 180);
        if (_settings.AlarmRingDurationSeconds == sec) return;
        _settings.AlarmRingDurationSeconds = sec;
        ScheduleDebouncedSave($"已保存强提醒响铃时长：{sec} 秒。");
    }

    partial void OnPrivacyHideToastTitleChanged(bool value)
    {
        if (_suppressChanges) return;
        _settings.PrivacyHideToastTitle = value;
        _settingsStore.Save(_settings);
        ShowStatus(value
            ? "已开启通知隐私模式：系统弹窗将隐藏具体任务标题与备注。"
            : "已关闭通知隐私模式：系统弹窗将正常显示任务标题。");
    }

    partial void OnCheckUpdatesEnabledChanged(bool value)
    {
        if (_suppressChanges) return;
        _settings.CheckUpdatesEnabled = value;
        _settingsStore.Save(_settings);
        _updateService.RescheduleTimer();
        ShowStatus(value ? "已开启每周自动检查更新（仅读取版本，绝不静默安装）。" : "已关闭自动检查更新。");
    }

    public void AddExtraQuietWindow(int startMinutes, int endMinutes)
    {
        int start = Math.Clamp(startMinutes, 0, 1439);
        int end = Math.Clamp(endMinutes, 0, 1439);
        if (start == end)
        {
            ShowStatus("开始和结束时间不能相同。", InfoBarSeverity.Warning);
            return;
        }

        List<QuietHoursWindow> current = _settings.GetQuietHoursExtraWindows().ToList();
        if (current.Count >= 5)
        {
            ShowStatus("最多添加 5 个额外静默时段。", InfoBarSeverity.Warning);
            return;
        }

        if (current.Any(w => w.StartMinutes == start && w.EndMinutes == end))
        {
            ShowStatus("该静默时段已存在。", InfoBarSeverity.Informational);
            return;
        }

        current.Add(new QuietHoursWindow(start, end));
        _settings.SetQuietHoursExtraWindows(current);
        _settingsStore.Save(_settings);
        SyncExtraQuietWindows();
        UpdateQuietHoursWindowSummary();
        ShowStatus($"已添加额外静默时段：{FormatMinutes(start)} – {FormatMinutes(end)}。", InfoBarSeverity.Success);
    }

    public void RemoveExtraQuietWindow(int index)
    {
        List<QuietHoursWindow> current = _settings.GetQuietHoursExtraWindows().ToList();
        if (index < 0 || index >= current.Count) return;

        QuietHoursWindow removed = current[index];
        current.RemoveAt(index);
        _settings.SetQuietHoursExtraWindows(current);
        _settingsStore.Save(_settings);
        SyncExtraQuietWindows();
        UpdateQuietHoursWindowSummary();
        ShowStatus($"已移除额外静默时段：{FormatMinutes(removed.StartMinutes)} – {FormatMinutes(removed.EndMinutes)}。");
    }

    private void SyncExtraQuietWindows()
    {
        IReadOnlyList<QuietHoursWindow> extras = _settings.GetQuietHoursExtraWindows();
        ExtraQuietWindows.Clear();
        for (int i = 0; i < extras.Count; i++)
        {
            QuietHoursWindow w = extras[i];
            string nextDay = w.StartMinutes > w.EndMinutes ? "次日 " : string.Empty;
            ExtraQuietWindows.Add(new ExtraQuietWindowDisplayItem(
                i,
                w.StartMinutes,
                w.EndMinutes,
                $"{FormatMinutes(w.StartMinutes)} – {nextDay}{FormatMinutes(w.EndMinutes)}"));
        }

        HasExtraQuietWindows = ExtraQuietWindows.Count > 0;
    }

    public void RefreshSnapshotSummary()
    {
        IReadOnlyList<DatabaseSnapshotInfo> snapshots = _backupService.ListSnapshots();
        if (snapshots.Count == 0)
        {
            SnapshotSummaryText = "当前暂无自动快照（应用每天会自动在本地保留最近 7 天快照）";
            return;
        }

        DatabaseSnapshotInfo latest = snapshots[0];
        string timeText = RelativeTimeFormatter.FormatRelativeDateTime(latest.CreatedUtc.ToUnixTimeMilliseconds());
        SnapshotSummaryText = $"已保留 {snapshots.Count} 份快照 · 最新：{latest.FileName}（{timeText}，{BackupAndSnapshotService.FormatFileSize(latest.SizeBytes)}）";
    }

    [RelayCommand]
    private async Task CreateSnapshotNowAsync()
    {
        try
        {
            DatabaseSnapshotInfo info = await _backupService.CreateSnapshotNowAsync(isAutomatic: false).ConfigureAwait(false);
            Diagnostics.RunOnUi(() =>
            {
                RefreshSnapshotSummary();
                ShowStatus($"已创建数据库快照：{info.FileName}。", InfoBarSeverity.Success);
            });
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "创建数据库快照");
            MainWindow.ShowErrorBanner(err.FriendlyMessage, technicalDetails: err.TechnicalDetails);
        }
    }

    private void SyncUpdateState()
    {
        IsCheckingUpdates = _updateService.IsChecking;
        UpdateStatusText = _updateService.StatusText;
        LatestReleaseInfo? update = _updateService.AvailableUpdate;
        HasAvailableUpdate = update is not null;
        AvailableUpdateTag = update?.TagName ?? string.Empty;
        AvailableUpdateNotes = string.IsNullOrWhiteSpace(update?.Body)
            ? string.Empty
            : (ToastTextHelper.TruncatePreview(update.Body, 220) ?? string.Empty);
    }

    [RelayCommand]
    private async Task CheckUpdatesNowAsync()
    {
        (bool ok, bool hasUpdate, string message) = await _updateService.CheckNowAsync(isManual: true).ConfigureAwait(false);
        Diagnostics.RunOnUi(() =>
        {
            SyncUpdateState();
            ShowStatus(message, hasUpdate ? InfoBarSeverity.Success : (ok ? InfoBarSeverity.Informational : InfoBarSeverity.Warning));
        });
    }

    [RelayCommand]
    private void OpenUpdateDownloadPage()
    {
        if (!_updateService.TryOpenDownloadPage())
        {
            ShowStatus("未能打开下载页面，请前往 GitHub Releases 查看最新版本。", InfoBarSeverity.Warning);
        }
    }

    partial void OnDefaultAckModeIndexChanged(int value)
    {
        if (_suppressChanges) return;
        AckMode mode = IndexToAckMode(value);
        _settings.DefaultAckMode = mode.ToWireString();
        _settingsStore.Save(_settings);
        ShowStatus($"已保存默认提醒强度：{mode.ToDisplayName()}。");
    }

    partial void OnTimerDefaultAckModeIndexChanged(int value)
    {
        if (_suppressChanges) return;
        AckMode mode = IndexToAckMode(value);
        _settings.TimerDefaultAckMode = mode.ToWireString();
        _settingsStore.Save(_settings);
        ShowStatus($"已保存倒计时默认提醒强度：{mode.ToDisplayName()}。");
    }

    partial void OnQuickAddDefaultPresetIndexChanged(int value)
    {
        if (_suppressChanges) return;
        string key = value switch
        {
            1 => DefaultScheduleCalculator.PresetTonight,
            2 => DefaultScheduleCalculator.PresetTomorrow,
            3 => DefaultScheduleCalculator.PresetWeekend,
            4 => DefaultScheduleCalculator.PresetInbox,
            _ => DefaultScheduleCalculator.PresetOneHour
        };
        _settings.QuickAddDefaultPreset = key;
        _settingsStore.Save(_settings);
        ShowStatus("已保存速记默认提醒时间选项。");
    }

    partial void OnDefaultLead3DaysChanged(bool value) => SaveDefaultLeadsIfNotSuppressed();
    partial void OnDefaultLead1DayChanged(bool value) => SaveDefaultLeadsIfNotSuppressed();
    partial void OnDefaultLead2HoursChanged(bool value) => SaveDefaultLeadsIfNotSuppressed();
    partial void OnDefaultLead30MinChanged(bool value) => SaveDefaultLeadsIfNotSuppressed();

    private void SaveDefaultLeadsIfNotSuppressed()
    {
        if (_suppressChanges) return;
        var list = new List<int>();
        if (DefaultLead3Days) list.Add(4320);
        if (DefaultLead1Day) list.Add(1440);
        if (DefaultLead2Hours) list.Add(120);
        if (DefaultLead30Min) list.Add(30);
        _settings.SetDefaultLeadReminders(list);
        _settingsStore.Save(_settings);
        ShowStatus("已保存截止日默认提前提醒节点。");
    }

    [RelayCommand]
    private void OpenWindowsStartupSettings()
    {
        try
        {
            Process.Start(new ProcessStartInfo("ms-settings:startupapps") { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "打开系统启动设置");
            MainWindow.ShowErrorBanner(err.FriendlyMessage, technicalDetails: err.TechnicalDetails);
        }
    }

    [RelayCommand]
    private void OpenWindowsNotificationSettings()
    {
        try
        {
            Process.Start(new ProcessStartInfo("ms-settings:notifications") { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "打开系统通知设置");
            MainWindow.ShowErrorBanner(err.FriendlyMessage, technicalDetails: err.TechnicalDetails);
        }
    }

    private void ScheduleDebouncedSave(string statusMessage, bool refreshDigest = false)
    {
        lock (_debounceLock)
        {
            _hasPendingDebouncedSave = true;
            _pendingDebounceMessage = statusMessage;
            _pendingRefreshDigest |= refreshDigest;

            _debounceSaveTimer ??= new Timer(OnDebouncedSaveElapsed, null, Timeout.Infinite, Timeout.Infinite);
            _debounceSaveTimer.Change(600, Timeout.Infinite);
        }
    }

    public void FlushPendingDebouncedSave()
    {
        string? message;
        bool refreshDigest;
        lock (_debounceLock)
        {
            if (!_hasPendingDebouncedSave) return;

            _hasPendingDebouncedSave = false;
            message = _pendingDebounceMessage;
            refreshDigest = _pendingRefreshDigest;
            _pendingDebounceMessage = null;
            _pendingRefreshDigest = false;
            _debounceSaveTimer?.Change(Timeout.Infinite, Timeout.Infinite);
        }

        _settingsStore.Save(_settings);
        if (refreshDigest)
        {
            _orchestrator.RefreshDigestSchedule();
        }

        if (!string.IsNullOrWhiteSpace(message))
        {
            ShowStatus(message);
        }
    }

    private void OnDebouncedSaveElapsed(object? state) =>
        Diagnostics.RunOnUi(FlushPendingDebouncedSave);

    partial void OnDefaultNagIntervalMinutesChanged(double value)
    {
        if (_suppressChanges || double.IsNaN(value)) return;
        int minutes = Math.Clamp((int)Math.Round(value), 1, 180);
        if (_settings.DefaultNagIntervalMinutes == minutes) return;
        _settings.DefaultNagIntervalMinutes = minutes;
        ScheduleDebouncedSave($"已保存默认重复催办间隔：{minutes} 分钟。");
    }

    partial void OnCalendarSubscriptionEnabledChanged(bool value)
    {
        if (_suppressChanges) return;
        _settings.CalendarSubscriptionEnabled = value;
        if (value && string.IsNullOrWhiteSpace(_settings.CalendarSubscriptionToken))
        {
            _settings.CalendarSubscriptionToken = AppSettings.GenerateCalendarSubscriptionToken();
        }

        _settingsStore.Save(_settings);
        UpdateCalendarSubscriptionUrl();
        ShowStatus(value ? "已开启本机 ICS 日历订阅（仅允许本机 127.0.0.1 访问）。" : "已关闭本机 ICS 日历订阅。");
    }

    private void UpdateCalendarSubscriptionUrl()
    {
        if (!_settings.CalendarSubscriptionEnabled || string.IsNullOrWhiteSpace(_settings.CalendarSubscriptionToken))
        {
            CalendarSubscriptionUrl = "开启后将生成仅本机可用的只读订阅链接（需携带访问令牌）。";
            return;
        }

        int port = Diagnostics.BoundPort > 0 ? Diagnostics.BoundPort : _settings.SyncPort;
        CalendarSubscriptionUrl = $"http://127.0.0.1:{port}/api/v1/calendar.ics?token={_settings.CalendarSubscriptionToken}";
    }

    [RelayCommand]
    private void CopyCalendarSubscriptionUrl()
    {
        if (!_settings.CalendarSubscriptionEnabled || string.IsNullOrWhiteSpace(_settings.CalendarSubscriptionToken))
        {
            ShowStatus("请先开启本机 ICS 日历订阅。");
            return;
        }

        UpdateCalendarSubscriptionUrl();
        ClipboardHelper.TrySetText(CalendarSubscriptionUrl);
        ShowStatus("已复制本机 ICS 日历订阅链接。");
    }

    [RelayCommand]
    private void RegenerateCalendarSubscriptionToken()
    {
        _settings.CalendarSubscriptionToken = AppSettings.GenerateCalendarSubscriptionToken();
        _settings.CalendarSubscriptionEnabled = true;
        _settingsStore.Save(_settings);
        _suppressChanges = true;
        try
        {
            CalendarSubscriptionEnabled = true;
        }
        finally
        {
            _suppressChanges = false;
        }

        UpdateCalendarSubscriptionUrl();
        ShowStatus("已重置本机 ICS 订阅令牌，旧链接已失效。");
    }

    partial void OnDefaultNagMaxCountChanged(double value)
    {
        if (_suppressChanges || double.IsNaN(value)) return;
        int count = Math.Clamp((int)Math.Round(value), 0, 100);
        if (_settings.DefaultNagMaxCount == count) return;
        _settings.DefaultNagMaxCount = count;
        ScheduleDebouncedSave(count == 0
            ? "已保存默认最大重复次数：不限次数。"
            : $"已保存默认最大重复次数：{count} 次。");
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
        ShowStatus($"已保存手机日历默认同步模式：{mode.ToDisplayName()}。");
    }

    partial void OnQuietHoursEnabledChanged(bool value)
    {
        if (_suppressChanges) return;
        _settings.QuietHoursEnabled = value;
        _settingsStore.Save(_settings);
        UpdateQuietHoursWindowSummary();
        ShowStatus(value
            ? $"已开启夜间静默时段（{FormatMinutes(_settings.QuietHoursStartMinutes)} – {FormatMinutes(_settings.QuietHoursEndMinutes)}）。"
            : "已关闭夜间静默时段。");
    }

    partial void OnQuietHoursStartTimeChanged(TimeSpan value)
    {
        if (_suppressChanges) return;
        int minutes = TimeSpanToMinutes(value);
        if (_settings.QuietHoursStartMinutes == minutes) return;
        _settings.QuietHoursStartMinutes = minutes;
        UpdateQuietHoursWindowSummary();
        ScheduleDebouncedSave($"已保存夜间静默开始时间：{FormatMinutes(minutes)}。");
    }

    partial void OnQuietHoursEndTimeChanged(TimeSpan value)
    {
        if (_suppressChanges) return;
        int minutes = TimeSpanToMinutes(value);
        if (_settings.QuietHoursEndMinutes == minutes) return;
        _settings.QuietHoursEndMinutes = minutes;
        UpdateQuietHoursWindowSummary();
        ScheduleDebouncedSave($"已保存夜间静默结束时间：{FormatMinutes(minutes)}。");
    }

    partial void OnQuietHoursAllowAlarmBypassChanged(bool value)
    {
        if (_suppressChanges) return;
        _settings.QuietHoursAllowAlarmBypass = value;
        _settingsStore.Save(_settings);
        UpdateQuietHoursWindowSummary();
        ShowStatus(value
            ? "已允许强提醒穿透夜间静默时段。"
            : "夜间静默时段内将静默所有通知。");
    }

    partial void OnMissedSummaryEnabledChanged(bool value)
    {
        if (_suppressChanges) return;
        _settings.MissedSummaryEnabled = value;
        _settingsStore.Save(_settings);
        _orchestrator.RefreshDigestSchedule();
        ShowStatus(value
            ? $"已开启每日错过汇总（每日 {FormatMinutes(_settings.MissedSummaryTimeMinutes)} 推送）。"
            : "已关闭每日错过汇总。");
    }

    partial void OnMissedSummaryTimeChanged(TimeSpan value)
    {
        if (_suppressChanges) return;
        int minutes = TimeSpanToMinutes(value);
        if (_settings.MissedSummaryTimeMinutes == minutes) return;
        _settings.MissedSummaryTimeMinutes = minutes;
        ScheduleDebouncedSave($"已保存每日汇总推送时间：{FormatMinutes(minutes)}。", refreshDigest: true);
    }

    partial void OnLlmModelPresetIndexChanged(int value)
    {
        if (_suppressChanges) return;
        string? presetModel = value switch
        {
            0 => "deepseek-flash",
            1 => "deepseek-v4-pro",
            2 => "deepseek-chat",
            _ => null
        };
        if (presetModel is not null && !string.Equals(LlmModel, presetModel, StringComparison.Ordinal))
        {
            LlmModel = presetModel;
            SaveAiEndpointSettings(showToast: true);
        }
    }

    partial void OnAsrProviderIndexChanged(int value)
    {
        if (_suppressChanges) return;
        AsrProvider provider = value switch
        {
            0 => AsrProvider.DeepSeek,
            1 => AsrProvider.OpenAiCompatible,
            _ => AsrProvider.None
        };
        IsOpenAiAsrSelected = provider == AsrProvider.OpenAiCompatible;
        _settings.AsrProvider = provider.ToWireString();
        _settingsStore.Save(_settings);
        _aiService.NotifyConfigChanged();

        string label = provider switch
        {
            AsrProvider.DeepSeek => "DeepSeek 原生语音（共用密钥）",
            AsrProvider.OpenAiCompatible => "OpenAI 兼容语音接口",
            _ => "已禁用云端语音"
        };
        ShowStatus($"已保存语音识别提供商：{label}。");
    }

    partial void OnPreferOfflineAiParserChanged(bool value)
    {
        if (_suppressChanges) return;
        _settings.PreferOfflineAiParser = value;
        _settingsStore.Save(_settings);
        _aiService.NotifyConfigChanged();
        ShowStatus(value
            ? "已切换为仅使用离线解析。"
            : "已切换为优先使用在线模型解析（失败时自动回退离线规则）。");
    }

    public void RefreshSecretBadges()
    {
        HasLlmApiKey = _aiService.HasLlmApiKey;
        LlmApiKeyStatusText = HasLlmApiKey ? "已加密保存" : "未配置";
        LlmApiKeyBadgeTone = HasLlmApiKey ? "Success" : "Neutral";

        HasAsrApiKey = _aiService.HasAsrApiKey;
        AsrApiKeyStatusText = HasAsrApiKey ? "已加密保存" : "共用模型密钥";
        AsrApiKeyBadgeTone = HasAsrApiKey ? "Success" : "Neutral";
    }

    public void SaveAiEndpointSettings(bool showToast = true)
    {
        string baseUrl = string.IsNullOrWhiteSpace(LlmBaseUrl) ? "https://api.deepseek.com" : LlmBaseUrl.Trim();
        string model = string.IsNullOrWhiteSpace(LlmModel) ? "deepseek-flash" : LlmModel.Trim();
        string asrBase = AsrBaseUrl?.Trim() ?? string.Empty;
        string asrModel = AsrModel?.Trim() ?? string.Empty;

        _settings.LlmBaseUrl = baseUrl;
        _settings.LlmModel = model;
        _settings.AsrBaseUrl = asrBase;
        _settings.AsrModel = asrModel;
        _settingsStore.Save(_settings);
        _aiService.NotifyConfigChanged();

        _suppressChanges = true;
        try
        {
            LlmBaseUrl = baseUrl;
            LlmModel = model;
            LlmModelPresetIndex = model switch
            {
                "deepseek-flash" => 0,
                "deepseek-v4-pro" => 1,
                "deepseek-chat" => 2,
                _ => 3
            };
            AsrBaseUrl = asrBase;
            AsrModel = asrModel;
        }
        finally
        {
            _suppressChanges = false;
        }

        if (showToast)
        {
            ShowStatus($"已保存模型接口配置（{model}）。", InfoBarSeverity.Success);
        }
    }

    // 01 §10: Returns bool so UI only clears PasswordBox on actual success.
    public bool SaveLlmApiKey(string? rawKey)
    {
        string trimmed = rawKey?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(trimmed))
        {
            ShowStatus("请输入有效的 API Key 后再点击保存。", InfoBarSeverity.Warning);
            return false;
        }

        try
        {
            _aiService.SaveLlmApiKey(trimmed);
            RefreshSecretBadges();
            ShowStatus("已使用本机安全加密保存 API Key，仅限当前电脑读取，绝不参与同步。", InfoBarSeverity.Success);
            return true;
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "保存 API Key");
            MainWindow.ShowErrorBanner(err.FriendlyMessage, technicalDetails: err.TechnicalDetails);
            return false;
        }
    }

    public void ClearLlmApiKey()
    {
        _aiService.ClearLlmApiKey();
        RefreshSecretBadges();
        ShowStatus("已清除本机保存的 API Key。");
    }

    public bool SaveAsrApiKey(string? rawKey)
    {
        string trimmed = rawKey?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(trimmed))
        {
            ShowStatus("请输入有效的语音 API Key 后再点击保存。", InfoBarSeverity.Warning);
            return false;
        }

        try
        {
            _aiService.SaveAsrApiKey(trimmed);
            RefreshSecretBadges();
            ShowStatus("已加密保存独立语音 API Key。", InfoBarSeverity.Success);
            return true;
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "保存语音 API Key");
            MainWindow.ShowErrorBanner(err.FriendlyMessage, technicalDetails: err.TechnicalDetails);
            return false;
        }
    }

    public void ClearAsrApiKey()
    {
        _aiService.ClearAsrApiKey();
        RefreshSecretBadges();
        ShowStatus("已清除独立语音 API Key（将回退共用模型密钥）。");
    }

    public async Task TestLlmConnectionAsync(string? unsavedApiKey = null)
    {
        if (IsTestingLlmConnection) return;

        SaveAiEndpointSettings(showToast: false);
        IsTestingLlmConnection = true;
        LlmTestResultText = "正在测试模型接口连通性（不消耗额度）…";
        HasLlmTestResult = true;

        try
        {
            AiRuntimeConfig cfg = _aiService.GetRuntimeConfig();
            LlmConnectionTestResult result = await _aiService
                .TestLlmConnectionAsync(cfg, unsavedApiKey)
                .ConfigureAwait(false);

            Diagnostics.RunOnUi(() =>
            {
                LlmTestResultText = result.Message;
                HasLlmTestResult = true;
                ShowStatus(result.Message, result.Success ? InfoBarSeverity.Success : InfoBarSeverity.Error);
            });
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "测试模型连通性");
            Diagnostics.RunOnUi(() =>
            {
                LlmTestResultText = err.FriendlyMessage;
                HasLlmTestResult = true;
                MainWindow.ShowErrorBanner(err.FriendlyMessage, technicalDetails: err.TechnicalDetails);
            });
        }
        finally
        {
            Diagnostics.RunOnUi(() => IsTestingLlmConnection = false);
        }
    }

    [RelayCommand]
    private async Task TriggerMissedSummaryTestAsync()
    {
        (_, bool sent, string message) = await _orchestrator
            .TriggerMissedSummaryNowAsync(allowEmptyTest: true)
            .ConfigureAwait(false);
        ShowStatus(message, sent ? InfoBarSeverity.Success : InfoBarSeverity.Warning);
    }

    [RelayCommand]
    private void OpenQuickAddTest() => App.ShowQuickAddGlobal();

    [RelayCommand]
    private void OpenDataDirectory()
    {
        try
        {
            Directory.CreateDirectory(Program.EffectiveDataDirectory);
            Process.Start(new ProcessStartInfo
            {
                FileName = Program.EffectiveDataDirectory,
                UseShellExecute = true
            });
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "打开数据目录");
            MainWindow.ShowErrorBanner(err.FriendlyMessage, technicalDetails: err.TechnicalDetails);
        }
    }

    [RelayCommand]
    public async Task RefreshSyncStatusAsync()
    {
        FirewallStatusSnapshot fw = await Task.Run(() =>
        {
            Diagnostics.RefreshLanAddresses();
            int expectedTcp = _lanServer.BoundPort > 0 ? _lanServer.BoundPort : _settings.SyncPort;
            return _firewall.CheckStatus(
                expectedTcpPort: expectedTcp,
                expectedUdpPort: _settings.UdpDiscoveryPort,
                usedFallbackPort: _lanServer.UsedFallbackPort,
                preferredPort: _lanServer.PreferredPort);
        }).ConfigureAwait(false);
        Diagnostics.RunOnUi(() =>
        {
            Diagnostics.FirewallTcpRuleExists = fw.TcpRuleExists;
            Diagnostics.FirewallUdpRuleExists = fw.UdpRuleExists;
            Diagnostics.FirewallStatusText = fw.SummaryText;
            Diagnostics.NetworkProfileWarning = fw.ProfileWarningText;
        });
        await LoadPairedDevicesAsync().ConfigureAwait(false);
        ShowStatus("已刷新局域网同步与防火墙状态。");
    }

    [RelayCommand]
    private async Task AddFirewallRulesAsync()
    {
        int tcpPort = Diagnostics.BoundPort > 0 ? Diagnostics.BoundPort : _settings.SyncPort;
        var (_, _, message) = await _firewall.RunAddFirewallRulesElevatedAsync(tcpPort, _settings.UdpDiscoveryPort, "Private");

        FirewallStatusSnapshot fw = await Task.Run(() => _firewall.CheckStatus(
            expectedTcpPort: tcpPort,
            expectedUdpPort: _settings.UdpDiscoveryPort,
            usedFallbackPort: _lanServer.UsedFallbackPort,
            preferredPort: _lanServer.PreferredPort)).ConfigureAwait(false);
        Diagnostics.RunOnUi(() =>
        {
            Diagnostics.FirewallTcpRuleExists = fw.TcpRuleExists;
            Diagnostics.FirewallUdpRuleExists = fw.UdpRuleExists;
            Diagnostics.FirewallStatusText = fw.SummaryText;
            Diagnostics.NetworkProfileWarning = fw.ProfileWarningText;
        });
        ShowStatus(message);
    }

    public void ShowStatus(string message, InfoBarSeverity severity = InfoBarSeverity.Informational, string? title = null) =>
        MainWindow.ShowGlobalBanner(message, title: title, severity: severity);

    private void UpdateQuietHoursWindowSummary()
    {
        string start = FormatMinutes(_settings.QuietHoursStartMinutes);
        string end = FormatMinutes(_settings.QuietHoursEndMinutes);
        if (!_settings.QuietHoursEnabled)
        {
            QuietHoursWindowSummary = $"当前未开启夜间静默（预设时段：{start} – {end}）";
        }
        else if (_settings.QuietHoursStartMinutes == _settings.QuietHoursEndMinutes)
        {
            QuietHoursWindowSummary = "开始与结束时间相同，夜间静默时段不会生效，请设置不同时间。";
        }
        else
        {
            string nextDayPrefix = _settings.QuietHoursStartMinutes > _settings.QuietHoursEndMinutes ? "次日 " : string.Empty;
            string bypassText = _settings.QuietHoursAllowAlarmBypass ? "允许强提醒穿透" : "全部提醒均静默";
            int extraCount = _settings.GetQuietHoursExtraWindows().Count;
            string extraSuffix = extraCount > 0 ? $" · 另含 {extraCount} 个额外时段" : string.Empty;
            QuietHoursWindowSummary = $"已生效：{start} – {nextDayPrefix}{end}（{bypassText}）{extraSuffix}";
        }
    }

    private static int AckModeToIndex(AckMode mode) => mode switch
    {
        AckMode.Confirm => 1,
        AckMode.Alarm => 2,
        _ => 0
    };

    private static AckMode IndexToAckMode(int idx) => idx switch
    {
        1 => AckMode.Confirm,
        2 => AckMode.Alarm,
        _ => AckMode.Notify
    };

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

        // N-50: Format timestamps through RelativeTimeFormatter.
        string pairedText = $"配对于 {RelativeTimeFormatter.FormatRelativeDateTime(peer.PairedAtMs)}";
        string lastSyncText = peer.LastSyncAtMs.HasValue
            ? $"最近同步：{RelativeTimeFormatter.FormatDiagnosticLogTime(peer.LastSyncAtMs.Value)}"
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
