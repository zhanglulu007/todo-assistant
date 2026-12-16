using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using Microsoft.Extensions.Logging;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Diagnostics;
using TodoAssistant.Core.Protocol;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Sync;

namespace TodoAssistant.App.Services;

/// <summary>
/// Handles UDP 52818 discovery fallback (responding unicast to TODOASSIST_DISCOVER 1)
/// and broadcasts PC online announcements (TODOASSIST_ONLINE 1) on startup, sleep resume,
/// and network address changes per spec/protocol.md §2.
/// </summary>
public sealed class UdpDiscoveryService : IAsyncDisposable
{
    private const string DiscoverPrefix = "TODOASSIST_DISCOVER 1";
    private const int OnlineBurstCount = 3;
    private const int OnlineBurstDelayMs = 400;

    private readonly AppSettings _settings;
    private readonly DiagnosticsState _diagnostics;
    private readonly AppDatabase _database;
    private readonly PowerMonitorService _powerMonitor;
    private readonly ILogger<UdpDiscoveryService> _logger;
    private readonly Lock _sync = new();

    private UdpClient? _listener;
    private CancellationTokenSource? _cts;
    private Task? _receiveTask;
    private Timer? _networkDebounceTimer;
    private Timer? _resumeDebounceTimer;
    private int _boundHttpPort;
    private bool _eventsHooked;

    public bool IsListening { get; private set; }

    public UdpDiscoveryService(
        AppSettings settings,
        DiagnosticsState diagnostics,
        AppDatabase database,
        PowerMonitorService powerMonitor,
        ILogger<UdpDiscoveryService> logger)
    {
        _settings = settings;
        _diagnostics = diagnostics;
        _database = database;
        _powerMonitor = powerMonitor;
        _logger = logger;
    }

    public void Start(int boundHttpPort)
    {
        StopInternal();

        _boundHttpPort = boundHttpPort;
        int udpPort = _settings.UdpDiscoveryPort > 0
            ? _settings.UdpDiscoveryPort
            : ProtocolConstants.DefaultUdpDiscoveryPort;

        try
        {
            var client = new UdpClient(AddressFamily.InterNetwork);
            client.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            client.EnableBroadcast = true;
            client.Client.Bind(new IPEndPoint(IPAddress.Any, udpPort));

            var cts = new CancellationTokenSource();
            lock (_sync)
            {
                _listener = client;
                _cts = cts;
                IsListening = true;
            }

            HookLifecycleEvents();

            _receiveTask = Task.Run(() => ReceiveLoopAsync(client, cts.Token));

            _diagnostics.RunOnUi(() =>
                _diagnostics.UdpDiscoveryStatusText = $"监听中 (UDP 0.0.0.0:{udpPort})");

            _ = Task.Run(async () =>
            {
                await BroadcastOnlineAsync(boundHttpPort, cts.Token).ConfigureAwait(false);
                try
                {
                    SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                        category: "udp",
                        action: "started",
                        summary: $"UDP 发现服务已启动于 0.0.0.0:{udpPort}，已广播在线通知",
                        details: $"httpPort={boundHttpPort}").ConfigureAwait(false);
                    _diagnostics.AddSpikeEvent(rec);
                }
                catch
                {
                    // Ignore diagnostic logging errors.
                }
            });
        }
        catch (Exception ex)
        {
            IsListening = false;
            _logger.LogWarning(ex, "Failed to bind UDP discovery listener on port {Port}.", udpPort);
            _diagnostics.RunOnUi(() =>
                _diagnostics.UdpDiscoveryStatusText = $"启动失败 ({ex.Message})");
        }
    }

    public async Task BroadcastOnlineAsync(int boundPort, CancellationToken cancellationToken = default)
    {
        if (boundPort <= 0)
        {
            return;
        }

        int udpPort = _settings.UdpDiscoveryPort > 0
            ? _settings.UdpDiscoveryPort
            : ProtocolConstants.DefaultUdpDiscoveryPort;

        byte[] payload = Encoding.UTF8.GetBytes(
            $"TODOASSIST_ONLINE 1 {_settings.DeviceId} {boundPort}");

        IReadOnlyList<IPAddress> targets = NetworkInfoHelper.GetBroadcastTargets();
        if (targets.Count == 0)
        {
            return;
        }

        try
        {
            using var sender = new UdpClient(AddressFamily.InterNetwork);
            sender.EnableBroadcast = true;

            for (int burst = 0; burst < OnlineBurstCount; burst++)
            {
                cancellationToken.ThrowIfCancellationRequested();

                foreach (IPAddress target in targets)
                {
                    try
                    {
                        await sender.SendAsync(payload, new IPEndPoint(target, udpPort), cancellationToken)
                            .ConfigureAwait(false);
                    }
                    catch (SocketException ex)
                    {
                        _logger.LogDebug(ex, "UDP online broadcast failed for target {Target}:{Port}.", target, udpPort);
                    }
                }

                if (burst + 1 < OnlineBurstCount)
                {
                    await Task.Delay(OnlineBurstDelayMs, cancellationToken).ConfigureAwait(false);
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown cancellation.
        }
        catch (Exception ex)
        {
            _logger.LogDebug(ex, "UDP online broadcast encountered an error.");
        }
    }

    public async Task StopAsync()
    {
        Task? receiveTask = StopInternal();
        if (receiveTask is not null)
        {
            try
            {
                await receiveTask.WaitAsync(TimeSpan.FromSeconds(1)).ConfigureAwait(false);
            }
            catch
            {
                // Ignore cancellation or timeout during shutdown.
            }
        }

        _diagnostics.RunOnUi(() => _diagnostics.UdpDiscoveryStatusText = "已停止");
    }

    private async Task ReceiveLoopAsync(UdpClient client, CancellationToken cancellationToken)
    {
        while (!cancellationToken.IsCancellationRequested)
        {
            UdpReceiveResult result;
            try
            {
                result = await client.ReceiveAsync(cancellationToken).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (SocketException ex)
            {
                if (cancellationToken.IsCancellationRequested)
                {
                    break;
                }

                _logger.LogDebug(ex, "UDP discovery receive socket error.");
                continue;
            }

            string text = Encoding.UTF8.GetString(result.Buffer).Trim();
            if (!text.Equals(DiscoverPrefix, StringComparison.Ordinal) &&
                !text.StartsWith(DiscoverPrefix + " ", StringComparison.Ordinal))
            {
                continue;
            }

            int httpPort = _boundHttpPort;
            if (httpPort <= 0)
            {
                continue;
            }

            try
            {
                var response = new UdpDiscoveryResponse
                {
                    App = ProtocolConstants.AppId,
                    Protocol = ProtocolConstants.ProtocolVersion,
                    DeviceId = _settings.DeviceId,
                    DeviceName = _settings.DeviceName,
                    Platform = ProtocolConstants.PlatformWindows,
                    ServerTime = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                    Port = httpPort
                };

                byte[] replyBytes = JsonSerializer.SerializeToUtf8Bytes(
                    response,
                    SyncJsonContext.Default.UdpDiscoveryResponse);

                await client.SendAsync(replyBytes, result.RemoteEndPoint, cancellationToken)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception ex)
            {
                _logger.LogDebug(ex, "Failed to reply unicast to UDP discover from {EndPoint}.", result.RemoteEndPoint);
            }
        }
    }

    private void HookLifecycleEvents()
    {
        lock (_sync)
        {
            if (_eventsHooked)
            {
                return;
            }

            _eventsHooked = true;
        }

        _powerMonitor.SystemResumed += OnSystemResumed;
        NetworkChange.NetworkAddressChanged += OnNetworkAddressChanged;
    }

    private void UnhookLifecycleEvents()
    {
        lock (_sync)
        {
            if (!_eventsHooked)
            {
                return;
            }

            _eventsHooked = false;
        }

        _powerMonitor.SystemResumed -= OnSystemResumed;
        NetworkChange.NetworkAddressChanged -= OnNetworkAddressChanged;
    }

    private void OnSystemResumed(object? sender, EventArgs e)
    {
        // S-16: 3s debounce on resume & move GetAllNetworkInterfaces() off UI thread via Task.Run.
        lock (_sync)
        {
            _resumeDebounceTimer?.Dispose();
            _resumeDebounceTimer = new Timer(_ =>
            {
                _ = Task.Run(() =>
                {
                    _diagnostics.RefreshLanAddresses();
                    TriggerOnlineAnnouncement("power_resume");
                });
            }, null, dueTime: 3000, period: Timeout.Infinite);
        }
    }

    private void OnNetworkAddressChanged(object? sender, EventArgs e)
    {
        lock (_sync)
        {
            _networkDebounceTimer?.Dispose();
            _networkDebounceTimer = new Timer(_ =>
            {
                _ = Task.Run(() =>
                {
                    _diagnostics.RefreshLanAddresses();
                    TriggerOnlineAnnouncement("network_changed");
                });
            }, null, dueTime: 1200, period: Timeout.Infinite);
        }
    }

    private void TriggerOnlineAnnouncement(string reason)
    {
        int port = _boundHttpPort;
        CancellationToken token;
        lock (_sync)
        {
            if (!IsListening || _cts is null || _cts.IsCancellationRequested || port <= 0)
            {
                return;
            }

            token = _cts.Token;
        }

        _ = Task.Run(async () =>
        {
            await BroadcastOnlineAsync(port, token).ConfigureAwait(false);
            try
            {
                SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                    category: "udp",
                    action: "online_broadcast",
                    summary: $"已广播 PC 在线通知 ({reason})",
                    details: $"port={port}").ConfigureAwait(false);
                _diagnostics.AddSpikeEvent(rec);
            }
            catch
            {
                // Non-fatal diagnostic log.
            }
        });
    }

    private Task? StopInternal()
    {
        UnhookLifecycleEvents();

        UdpClient? listener;
        CancellationTokenSource? cts;
        Task? receiveTask;
        Timer? debounceTimer;
        Timer? resumeTimer;

        lock (_sync)
        {
            IsListening = false;
            listener = _listener;
            cts = _cts;
            receiveTask = _receiveTask;
            debounceTimer = _networkDebounceTimer;
            resumeTimer = _resumeDebounceTimer;
            _listener = null;
            _cts = null;
            _receiveTask = null;
            _networkDebounceTimer = null;
            _resumeDebounceTimer = null;
        }

        debounceTimer?.Dispose();
        resumeTimer?.Dispose();

        // S-16: Cancel first and give receiveTask a brief window to exit cleanly BEFORE disposing socket/CTS.
        try
        {
            cts?.Cancel();
        }
        catch
        {
            // Ignore cancellation errors.
        }

        if (receiveTask is not null)
        {
            try
            {
                receiveTask.Wait(TimeSpan.FromMilliseconds(300));
            }
            catch
            {
                // Best-effort wait before closing socket.
            }
        }

        try
        {
            listener?.Close();
            listener?.Dispose();
        }
        catch
        {
            // Ignore close errors.
        }

        cts?.Dispose();
        return receiveTask;
    }

    public async ValueTask DisposeAsync()
    {
        await StopAsync().ConfigureAwait(false);
    }
}
