using System.Collections.ObjectModel;
using System.Diagnostics;
using System.Reflection;
using CommunityToolkit.Mvvm.ComponentModel;
using Microsoft.UI.Dispatching;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Diagnostics;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.Services;

public sealed partial class DiagnosticsState : ObservableObject, IUiDispatcher
{
    private const int MaxInMemoryLogs = 250;
    private DispatcherQueue? _dispatcherQueue;

    public string AppVersion { get; } = ResolveAppVersion();

    public ObservableCollection<HttpRequestLogEntry> HttpRequests { get; } = [];
    public ObservableCollection<SpikeEventRecord> SpikeEvents { get; } = [];
    public ObservableCollection<LanAddressInfo> LanAddresses { get; } = [];

    [ObservableProperty]
    public partial string DeviceId { get; set; }

    [ObservableProperty]
    public partial string DeviceName { get; set; }

    [ObservableProperty]
    public partial string DatabasePath { get; set; }

    [ObservableProperty]
    public partial string DatabaseJournalMode { get; set; }

    [ObservableProperty]
    public partial string SettingsPath { get; set; }

    [ObservableProperty]
    public partial bool ServerRunning { get; set; }

    [ObservableProperty]
    public partial int BoundPort { get; set; }

    [ObservableProperty]
    public partial string ServerStatusText { get; set; }

    [ObservableProperty]
    public partial bool MdnsRegistered { get; set; }

    [ObservableProperty]
    public partial string MdnsBackend { get; set; }

    [ObservableProperty]
    public partial string MdnsStatusText { get; set; }

    [ObservableProperty]
    public partial string MdnsServiceFullName { get; set; }

    [ObservableProperty]
    public partial bool ToastRegistered { get; set; }

    [ObservableProperty]
    public partial string ToastStatusText { get; set; }

    [ObservableProperty]
    public partial int PendingReminderCount { get; set; }

    [ObservableProperty]
    public partial string LastPowerEventText { get; set; }

    [ObservableProperty]
    public partial bool FirewallTcpRuleExists { get; set; }

    [ObservableProperty]
    public partial bool FirewallUdpRuleExists { get; set; }

    [ObservableProperty]
    public partial string FirewallStatusText { get; set; }

    [ObservableProperty]
    public partial string NetworkProfileWarning { get; set; }

    [ObservableProperty]
    public partial int ConnectedWsClientCount { get; set; }

    [ObservableProperty]
    public partial int PairedPeerCount { get; set; }

    [ObservableProperty]
    public partial string LastSyncSummary { get; set; }

    [ObservableProperty]
    public partial string UdpDiscoveryStatusText { get; set; }

    [ObservableProperty]
    public partial string LanAddressesSummary { get; set; }

    public DiagnosticsState()
    {
        DeviceId = string.Empty;
        DeviceName = string.Empty;
        DatabasePath = string.Empty;
        DatabaseJournalMode = "unknown";
        SettingsPath = string.Empty;
        ServerStatusText = "未启动";
        MdnsBackend = "未启动";
        MdnsStatusText = "初始化中...";
        MdnsServiceFullName = string.Empty;
        ToastStatusText = "未注册";
        LastPowerEventText = "无";
        FirewallStatusText = "未检查";
        NetworkProfileWarning = string.Empty;
        LastSyncSummary = "尚无同步记录";
        UdpDiscoveryStatusText = "未启动";
        LanAddressesSummary = "正在检测...";
    }

    public bool HasThreadAccess => _dispatcherQueue is null || _dispatcherQueue.HasThreadAccess;

    public void AttachDispatcher(DispatcherQueue dispatcherQueue)
    {
        _dispatcherQueue = dispatcherQueue;
    }

    [Conditional("DEBUG")]
    public void AssertUiThread()
    {
        DispatcherQueue? queue = _dispatcherQueue;
        Debug.Assert(queue is null || queue.HasThreadAccess, "UI-bound state mutated off the WinUI dispatcher thread.");
    }

    public void RunOnUi(Action action)
    {
        DispatcherQueue? queue = _dispatcherQueue;
        if (queue is null || queue.HasThreadAccess)
        {
            action();
            return;
        }

        queue.TryEnqueue(() => action());
    }

    public Task RunOnUiAsync(Func<Task> action)
    {
        ArgumentNullException.ThrowIfNull(action);

        DispatcherQueue? queue = _dispatcherQueue;
        if (queue is null || queue.HasThreadAccess)
        {
            return action();
        }

        var tcs = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        bool enqueued = queue.TryEnqueue(async () =>
        {
            try
            {
                await action();
                tcs.TrySetResult();
            }
            catch (Exception ex)
            {
                tcs.TrySetException(ex);
            }
        });

        if (!enqueued)
        {
            tcs.TrySetCanceled();
        }

        return tcs.Task;
    }

    public void AddHttpRequest(HttpRequestLogEntry entry)
    {
        RunOnUi(() =>
        {
            HttpRequests.Insert(0, entry);
            while (HttpRequests.Count > MaxInMemoryLogs)
            {
                HttpRequests.RemoveAt(HttpRequests.Count - 1);
            }
        });
    }

    public void SetSpikeEvents(IEnumerable<SpikeEventRecord> records)
    {
        var snapshot = records.ToList();
        RunOnUi(() =>
        {
            SpikeEvents.Clear();
            foreach (SpikeEventRecord item in snapshot)
            {
                SpikeEvents.Add(item);
            }
        });
    }

    public void AddSpikeEvent(SpikeEventRecord record)
    {
        RunOnUi(() =>
        {
            SpikeEvents.Insert(0, record);
            while (SpikeEvents.Count > MaxInMemoryLogs)
            {
                SpikeEvents.RemoveAt(SpikeEvents.Count - 1);
            }
        });
    }

    public void ClearSpikeEventsUi()
    {
        RunOnUi(() => SpikeEvents.Clear());
    }

    public void RefreshLanAddresses()
    {
        IReadOnlyList<LanAddressInfo> addresses = NetworkInfoHelper.GetActiveIpv4Addresses();
        string summary = addresses.Count == 0
            ? "未检测到活跃局域网 IPv4"
            : string.Join(", ", addresses.Select(a => a.IpAddress));
        RunOnUi(() =>
        {
            LanAddresses.Clear();
            foreach (LanAddressInfo addr in addresses)
            {
                LanAddresses.Add(addr);
            }

            LanAddressesSummary = summary;
        });
    }

    private static string ResolveAppVersion()
    {
        Assembly assembly = typeof(DiagnosticsState).Assembly;
        string? info = assembly.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion;
        if (!string.IsNullOrWhiteSpace(info))
        {
            string clean = info.Split('+', 2)[0].Split('-', 2)[0].Trim();
            if (!string.IsNullOrWhiteSpace(clean))
            {
                return clean.StartsWith('v') ? clean : $"v{clean}";
            }
        }

        Version? version = assembly.GetName().Version;
        return version is null ? "v1.6.0" : $"v{version.Major}.{version.Minor}.{Math.Max(0, version.Build)}";
    }
}
