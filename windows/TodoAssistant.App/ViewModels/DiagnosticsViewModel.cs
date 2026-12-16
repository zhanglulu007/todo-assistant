using System.Collections.Specialized;
using System.Diagnostics;
using System.Globalization;
using System.IO.Compression;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using Microsoft.UI.Xaml.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.Views;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Settings;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.ViewModels;

public sealed partial class DiagnosticsViewModel : ObservableObject
{
    private readonly NotificationService _notifications;
    private readonly FirewallService _firewall;
    private readonly AppDatabase _database;
    private readonly AppSettings _settings;
    private readonly SettingsStore _settingsStore;
    private readonly LanSyncServerService _lanServer;
    private readonly RollingFileLoggerProvider _fileLogger;

    public DiagnosticsState State { get; }

    [ObservableProperty]
    public partial bool IsRefreshingNetwork { get; set; }

    [ObservableProperty]
    public partial bool IsExportingBundle { get; set; }

    [ObservableProperty]
    public partial bool IsDebugLoggingEnabled { get; set; }

    [ObservableProperty]
    public partial bool HasHttpRequests { get; set; }

    [ObservableProperty]
    public partial bool HasNoHttpRequests { get; set; }

    [ObservableProperty]
    public partial bool HasSpikeEvents { get; set; }

    [ObservableProperty]
    public partial bool HasNoSpikeEvents { get; set; }

    [ObservableProperty]
    public partial bool HasLanAddresses { get; set; }

    [ObservableProperty]
    public partial bool HasNoLanAddresses { get; set; }

    public DiagnosticsViewModel(
        DiagnosticsState state,
        NotificationService notifications,
        FirewallService firewall,
        AppDatabase database,
        AppSettings settings,
        SettingsStore settingsStore,
        LanSyncServerService lanServer,
        RollingFileLoggerProvider fileLogger)
    {
        State = state;
        _notifications = notifications;
        _firewall = firewall;
        _database = database;
        _settings = settings;
        _settingsStore = settingsStore;
        _lanServer = lanServer;
        _fileLogger = fileLogger;
        IsDebugLoggingEnabled = _fileLogger.IsDebugEnabled;

        UpdateEmptyStates();
        State.HttpRequests.CollectionChanged += OnCollectionsChanged;
        State.SpikeEvents.CollectionChanged += OnCollectionsChanged;
        State.LanAddresses.CollectionChanged += OnCollectionsChanged;
    }

    partial void OnIsDebugLoggingEnabledChanged(bool value)
    {
        _fileLogger.IsDebugEnabled = value;
    }

    public void DetachCollectionHandlers()
    {
        State.HttpRequests.CollectionChanged -= OnCollectionsChanged;
        State.SpikeEvents.CollectionChanged -= OnCollectionsChanged;
        State.LanAddresses.CollectionChanged -= OnCollectionsChanged;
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
        HasLanAddresses = State.LanAddresses.Count > 0;
        HasNoLanAddresses = !HasLanAddresses;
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
            $"已安排 10 秒后提醒（{RelativeTimeFormatter.FormatClockTime(reminder.DueAtUtc.ToUnixTimeMilliseconds())}）",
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
                int expectedTcp = _lanServer.BoundPort > 0 ? _lanServer.BoundPort : _settings.SyncPort;
                return _firewall.CheckStatus(
                    expectedTcpPort: expectedTcp,
                    expectedUdpPort: _settings.UdpDiscoveryPort,
                    usedFallbackPort: _lanServer.UsedFallbackPort,
                    preferredPort: _lanServer.PreferredPort);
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

    /// <summary>
    /// E-08: Exports a sanitized diagnostic bundle ZIP (logs, startup-trace, sanitized settings, summary).
    /// Strictly excludes *.db* and ai_secrets.json so no user tasks or API keys ever leak.
    /// </summary>
    [RelayCommand]
    private async Task ExportDiagnosticBundleAsync()
    {
        if (IsExportingBundle) return;

        IsExportingBundle = true;
        try
        {
            string summaryText = BuildDiagnosticSummaryText();
            string zipPath = await Task.Run(() => BuildDiagnosticBundleZip(summaryText)).ConfigureAwait(false);

            MainWindow.ShowGlobalBanner(
                $"诊断包已导出至：{zipPath}（不含数据库与密钥文件）",
                title: "导出成功",
                severity: InfoBarSeverity.Success,
                autoDismissMs: 7000);

            try
            {
                Process.Start(new ProcessStartInfo("explorer.exe", $"/select,\"{zipPath}\"") { UseShellExecute = true });
            }
            catch
            {
                // Best-effort reveal in Explorer.
            }
        }
        catch (Exception ex)
        {
            App.WriteCrashLog("ExportDiagnosticBundle", ex);
            MainWindow.ShowGlobalBanner("导出诊断包失败，请检查数据目录权限。", severity: InfoBarSeverity.Error);
        }
        finally
        {
            State.RunOnUi(() => IsExportingBundle = false);
        }
    }

    private string BuildDiagnosticBundleZip(string summaryText)
    {
        string dataDir = Program.EffectiveDataDirectory;
        string backupsDir = AppPaths.GetBackupsDirectory(dataDir);
        Directory.CreateDirectory(backupsDir);

        string stamp = DateTimeOffset.Now.ToString("yyyyMMdd-HHmmss", CultureInfo.InvariantCulture);
        string zipPath = Path.Combine(backupsDir, $"todoassistant-diag-{stamp}.zip");

        using var archive = ZipFile.Open(zipPath, ZipArchiveMode.Create);

        // 1. Diagnostic summary & version metadata
        AddUtf8Entry(archive, "summary.txt", summaryText);

        // 2. Sanitized settings.json (strip URL query strings & secrets)
        if (File.Exists(_settingsStore.SettingsFilePath))
        {
            string rawSettings = File.ReadAllText(_settingsStore.SettingsFilePath, Encoding.UTF8);
            string sanitized = SanitizeSettingsJson(rawSettings);
            AddUtf8Entry(archive, "settings-sanitized.json", sanitized);
        }

        // 3. startup-trace.log & crash logs (explicitly whitelisted .log files only)
        foreach (string logFileName in new[]
                 {
                     "startup-trace.log",
                     "startup-error.log",
                     "unhandled-error.log",
                     "navigation-error.log",
                     "ui-errors.log",
                     "appdomain-unhandled.log",
                     "unobserved-task.log"
                 })
        {
            string fullPath = Path.Combine(dataDir, logFileName);
            if (File.Exists(fullPath))
            {
                TryAddFileCopyEntry(archive, fullPath, logFileName);
            }
        }

        // 4. Rolling file logs (<dataDir>/logs/app-*.log)
        if (Directory.Exists(_fileLogger.LogsDirectory))
        {
            foreach (FileInfo logFile in new DirectoryInfo(_fileLogger.LogsDirectory)
                .GetFiles("app-*.log")
                .OrderByDescending(f => f.LastWriteTimeUtc)
                .Take(5))
            {
                TryAddFileCopyEntry(archive, logFile.FullName, $"logs/{logFile.Name}");
            }
        }

        return zipPath;
    }

    private static void AddUtf8Entry(ZipArchive archive, string entryName, string content)
    {
        ZipArchiveEntry entry = archive.CreateEntry(entryName, CompressionLevel.Optimal);
        using var writer = new StreamWriter(entry.Open(), Encoding.UTF8);
        writer.Write(content);
    }

    private static void TryAddFileCopyEntry(ZipArchive archive, string sourcePath, string entryName)
    {
        try
        {
            using var fs = new FileStream(sourcePath, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
            ZipArchiveEntry entry = archive.CreateEntry(entryName, CompressionLevel.Optimal);
            using Stream dest = entry.Open();
            fs.CopyTo(dest);
        }
        catch
        {
            // Skip unreadable/locked log file cleanly.
        }
    }

    public static string SanitizeSettingsJson(string rawJson)
    {
        try
        {
            JsonNode? node = JsonNode.Parse(rawJson);
            if (node is JsonObject obj)
            {
                StripUrlQueryOnProperty(obj, "llmBaseUrl");
                StripUrlQueryOnProperty(obj, "asrBaseUrl");
                // P1-12: Redact localhost ICS bearer token so diagnostic ZIPs never leak calendar subscription credentials.
                if (obj["calendarSubscriptionToken"] is JsonValue tokVal &&
                    tokVal.TryGetValue(out string? tokStr) &&
                    !string.IsNullOrWhiteSpace(tokStr))
                {
                    obj["calendarSubscriptionToken"] = "<redacted>";
                }

                return obj.ToJsonString(new JsonSerializerOptions { WriteIndented = true });
            }
        }
        catch
        {
            // Fallback to safe marker if settings JSON is malformed.
        }

        return "{\"note\":\"settings.json could not be parsed cleanly\"}";
    }

    private static void StripUrlQueryOnProperty(JsonObject obj, string propName)
    {
        if (obj[propName] is JsonValue val && val.TryGetValue(out string? rawUrl) && !string.IsNullOrWhiteSpace(rawUrl))
        {
            int qIdx = rawUrl.IndexOf('?');
            if (qIdx >= 0)
            {
                obj[propName] = rawUrl[..qIdx] + "?<redacted>";
            }
        }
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
        ClipboardHelper.TrySetText(State.DeviceId);
        MainWindow.ShowGlobalBanner("已复制设备 ID 到剪贴板。", severity: InfoBarSeverity.Success);
    }

    [RelayCommand]
    private void CopyDiagnosticSummary()
    {
        ClipboardHelper.TrySetText(BuildDiagnosticSummaryText());
        MainWindow.ShowGlobalBanner("已复制完整系统诊断摘要到剪贴板。", severity: InfoBarSeverity.Success);
    }

    private string BuildDiagnosticSummaryText()
    {
        var sb = new StringBuilder();
        sb.AppendLine("=== TodoAssistant Windows 系统诊断摘要 ===");
        sb.AppendLine($"应用版本: {State.AppVersion}");
        sb.AppendLine($"操作系统: {Environment.OSVersion}");
        sb.AppendLine($"时间: {DateTimeOffset.Now:yyyy-MM-dd HH:mm:ss zzz}");
        sb.AppendLine($"设备名称: {State.DeviceName}");
        sb.AppendLine($"设备 ID: {State.DeviceId}");
        sb.AppendLine($"数据库: {State.DatabasePath} (Journal={State.DatabaseJournalMode}, Schema=v{_database.CurrentSchemaVersion}, ReadOnlyFallback={_database.IsReadOnlyFallback})");
        sb.AppendLine($"通知服务: {(State.ToastRegistered ? "已注册" : "未注册")} | {State.ToastStatusText}");
        sb.AppendLine($"待触发提醒数: {State.PendingReminderCount}");
        sb.AppendLine($"电源事件: {State.LastPowerEventText}");
        sb.AppendLine($"局域网同步服务: {(State.ServerRunning ? "运行中" : "未运行")} (Port={State.BoundPort}, Fallback={_lanServer.UsedFallbackPort}, QuickPulls={_lanServer.QuickPullCount}) | {State.ServerStatusText}");
        sb.AppendLine($"mDNS 广播: {(State.MdnsRegistered ? "正常" : "异常")} ({State.MdnsBackend}) | {State.MdnsStatusText}");
        sb.AppendLine($"UDP 发现: {State.UdpDiscoveryStatusText}");
        sb.AppendLine($"防火墙规则: TCP={(State.FirewallTcpRuleExists ? "已放行" : "缺失")}, UDP={(State.FirewallUdpRuleExists ? "已放行" : "缺失")} | {State.FirewallStatusText}");
        sb.AppendLine($"局域网 IP: {State.LanAddressesSummary}");
        sb.AppendLine($"已配对设备: {State.PairedPeerCount} | 实时 WS 连接: {State.ConnectedWsClientCount}");
        sb.AppendLine($"最近同步: {State.LastSyncSummary}");
        sb.AppendLine($"文件日志级别: {_fileLogger.MinimumLevel} ({_fileLogger.LogsDirectory})");
        if (!string.IsNullOrWhiteSpace(State.NetworkProfileWarning))
        {
            sb.AppendLine($"网络提示: {State.NetworkProfileWarning}");
        }

        return sb.ToString();
    }

    public void CopyPingUrl(string ipAddress)
    {
        int port = State.BoundPort > 0 ? State.BoundPort : _settings.SyncPort;
        string url = $"http://{ipAddress}:{port}/api/v1/ping";
        ClipboardHelper.TrySetText(url);
        MainWindow.ShowGlobalBanner($"已复制测试链接：{url}", severity: InfoBarSeverity.Success);
    }
}
