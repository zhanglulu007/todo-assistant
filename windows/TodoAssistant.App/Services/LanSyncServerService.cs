using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Diagnostics;
using TodoAssistant.Core.Protocol;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Sync;

namespace TodoAssistant.App.Services;

/// <summary>
/// Embedded Kestrel HTTP + WebSocket server hosting the TodoAssistant LAN sync API (v1),
/// managing authenticated WebSocket change notifications, mDNS advertisement, and UDP discovery.
/// </summary>
public sealed class LanSyncServerService : IHostedService, IAsyncDisposable
{
    private const int MaxSyncBodyBytes = 32 * 1024 * 1024;
    private const int MaxPairBodyBytes = 64 * 1024;
    private const int MaxWsMessageBytes = 64 * 1024;
    private const int BroadcastDebounceMs = 300;
    private const int LogFlushIntervalMs = 30_000;
    private const int MaxBufferedHttpLogs = 512;

    private sealed class ConnectedWsClient(Guid connectionId, string deviceId, string deviceName, WebSocket socket)
    {
        public Guid ConnectionId { get; } = connectionId;
        public string DeviceId { get; } = deviceId;
        public string DeviceName { get; } = deviceName;
        public WebSocket Socket { get; } = socket;
        public SemaphoreSlim SendGate { get; } = new(1, 1);
    }

    private readonly AppSettings _settings;
    private readonly DiagnosticsState _diagnostics;
    private readonly AppDatabase _database;
    private readonly TodoRepository _repository;
    private readonly PairingSessionManager _pairingManager;
    private readonly SyncProtocolProcessor _syncProcessor;
    private readonly MdnsAdvertiserService _mdns;
    private readonly UdpDiscoveryService _udpDiscovery;
#if DEBUG
    private readonly NotificationService _notifications;
    private readonly FirewallService _firewall;
    private readonly TrayIconService _trayIcon;
#endif
    private readonly ILogger<LanSyncServerService> _logger;

    // S-23: Keyed by DeviceId with atomic AddOrUpdate so each peer cleanly owns at most one live socket.
    private readonly ConcurrentDictionary<string, ConnectedWsClient> _wsClients = new(StringComparer.Ordinal);
    // S-15: Bounded in-memory buffer flushed in batches every 30s; quick-check /sync/pull counted in memory.
    private readonly ConcurrentQueue<PendingSpikeEvent> _pendingLogBuffer = new();
    private readonly Lock _broadcastLock = new();
    private Timer? _broadcastDebounceTimer;
    private Timer? _logFlushTimer;
    private bool _hasPendingBroadcast;
    private string? _pendingBroadcastOrigin;
    private volatile bool _closing;
    private int _stoppedOnce;
    private long _quickPullCounter;
    private WebApplication? _webApp;
    private int _boundPort;
    private long _lastChangeTimestampMs;
    private bool _eventsHooked;

    public int BoundPort => _boundPort;
    public int PreferredPort { get; private set; }
    public bool UsedFallbackPort { get; private set; }
    public long QuickPullCount => Interlocked.Read(ref _quickPullCounter);
    public bool IsRunning => _webApp is not null;
    public int ConnectedWsClientCount => _wsClients.Count;

    public LanSyncServerService(
        AppSettings settings,
        DiagnosticsState diagnostics,
        AppDatabase database,
        TodoRepository repository,
        PairingSessionManager pairingManager,
        SyncProtocolProcessor syncProcessor,
        MdnsAdvertiserService mdns,
        UdpDiscoveryService udpDiscovery,
        NotificationService notifications,
        FirewallService firewall,
        TrayIconService trayIcon,
        ILogger<LanSyncServerService> logger)
    {
        _settings = settings;
        _diagnostics = diagnostics;
        _database = database;
        _repository = repository;
        _pairingManager = pairingManager;
        _syncProcessor = syncProcessor;
        _mdns = mdns;
        _udpDiscovery = udpDiscovery;
#if DEBUG
        _notifications = notifications;
        _firewall = firewall;
        _trayIcon = trayIcon;
#else
        _ = notifications;
        _ = firewall;
        _ = trayIcon;
#endif
        _logger = logger;
    }

    public async Task StartAsync(CancellationToken cancellationToken)
    {
        _diagnostics.RefreshLanAddresses();
        await RefreshPairedPeerCountAsync(cancellationToken).ConfigureAwait(false);

        bool isolatedMode = Program.IsIsolatedDataDir;
        int preferredPort = isolatedMode
            ? 0
            : (_settings.SyncPort > 0
                ? _settings.SyncPort
                : ProtocolConstants.DefaultHttpPort);

        WebApplication? app = null;
        bool usedFallbackPort = false;

        try
        {
            app = BuildWebApplication(preferredPort);
            await app.StartAsync(cancellationToken).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to bind preferred port {Port}; falling back to ephemeral port 0.", preferredPort);
            if (app is not null)
            {
                await app.DisposeAsync().ConfigureAwait(false);
            }

            usedFallbackPort = true;
            app = BuildWebApplication(0);
            await app.StartAsync(cancellationToken).ConfigureAwait(false);
        }

        _webApp = app;
        _boundPort = ExtractBoundPort(app, preferredPort);
        PreferredPort = preferredPort;
        UsedFallbackPort = usedFallbackPort;
        _closing = false;
        Interlocked.Exchange(ref _stoppedOnce, 0);

        _broadcastDebounceTimer?.Dispose();
        _broadcastDebounceTimer = new Timer(OnBroadcastDebounceElapsed, null, Timeout.Infinite, Timeout.Infinite);
        _logFlushTimer?.Dispose();
        _logFlushTimer = new Timer(_ => _ = FlushPendingLogBufferAsync(), null, LogFlushIntervalMs, LogFlushIntervalMs);

        HookSyncEvents();

        string statusText = isolatedMode
            ? $"运行中（隔离模式 0.0.0.0:{_boundPort}）"
            : usedFallbackPort
                ? $"运行中（端口 {preferredPort} 被占用，已回退到 {_boundPort}）"
                : $"运行中（0.0.0.0:{_boundPort}）";

        _diagnostics.RunOnUi(() =>
        {
            _diagnostics.ServerRunning = true;
            _diagnostics.BoundPort = _boundPort;
            _diagnostics.ServerStatusText = statusText;
        });

        try
        {
            SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                category: "server",
                action: "started",
                summary: $"Kestrel 服务已启动于 0.0.0.0:{_boundPort}",
                details: usedFallbackPort ? $"preferredPort={preferredPort} was busy" : null,
                cancellationToken: cancellationToken).ConfigureAwait(false);
            _diagnostics.AddSpikeEvent(rec);
        }
        catch
        {
            // Ignore logging error.
        }

        if (!isolatedMode)
        {
            // Advertise actual bound port via mDNS and start UDP discovery + online announcement.
            await _mdns.StartAdvertisingAsync(
                _settings.DeviceId,
                _settings.DeviceName,
                _boundPort,
                forceFallback: false,
                cancellationToken: cancellationToken).ConfigureAwait(false);

            _udpDiscovery.Start(_boundPort);
        }
        else
        {
            _diagnostics.RunOnUi(() =>
            {
                _diagnostics.MdnsStatusText = "隔离模式（已跳过 mDNS 广播）";
                _diagnostics.UdpDiscoveryStatusText = "隔离模式（已跳过 UDP 52818）";
            });
        }
    }

    public async Task StopAsync(CancellationToken cancellationToken)
    {
        if (Interlocked.Exchange(ref _stoppedOnce, 1) != 0)
        {
            return;
        }

        // S-25: Mark closing BEFORE cancelling debounce & closing sockets so no stale broadcasts fire during shutdown.
        _closing = true;
        UnhookSyncEvents();

        _broadcastDebounceTimer?.Change(Timeout.Infinite, Timeout.Infinite);
        _broadcastDebounceTimer?.Dispose();
        _broadcastDebounceTimer = null;

        _logFlushTimer?.Change(Timeout.Infinite, Timeout.Infinite);
        _logFlushTimer?.Dispose();
        _logFlushTimer = null;
        await FlushPendingLogBufferAsync().ConfigureAwait(false);

        // Broadcast a final data_changed notification if recent changes occurred and clients are connected,
        // then wait briefly (up to 1s total) for WebSocket sends / close handshakes before stopping Kestrel.
        if (!_wsClients.IsEmpty)
        {
            using var wsStopCts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
            wsStopCts.CancelAfter(TimeSpan.FromSeconds(1));

            try
            {
                long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                long lastChange = Interlocked.Read(ref _lastChangeTimestampMs);
                if (lastChange > 0 && (nowMs - lastChange) <= 30_000L)
                {
                    await BroadcastDataChangedAsync(_settings.DeviceId, wsStopCts.Token, allowWhileClosing: true).ConfigureAwait(false);
                    await Task.Delay(150, wsStopCts.Token).ConfigureAwait(false);
                }

                await CloseAllWebSocketsAsync("Server shutting down", wsStopCts.Token).ConfigureAwait(false);
            }
            catch
            {
                // Best-effort graceful WS flush/close within 1 second budget.
            }
        }

        await _udpDiscovery.StopAsync().ConfigureAwait(false);
        await _mdns.StopAdvertisingAsync().ConfigureAwait(false);

        WebApplication? app = _webApp;
        _webApp = null;

        if (app is not null)
        {
            try
            {
                await app.StopAsync(cancellationToken).ConfigureAwait(false);
            }
            finally
            {
                await app.DisposeAsync().ConfigureAwait(false);
            }
        }

        _diagnostics.RunOnUi(() =>
        {
            _diagnostics.ServerRunning = false;
            _diagnostics.ServerStatusText = "已停止";
            _diagnostics.ConnectedWsClientCount = 0;
        });
    }

    public async Task DisconnectPeerWebSocketsAsync(string deviceId)
    {
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            return;
        }

        if (_wsClients.TryRemove(deviceId, out ConnectedWsClient? client))
        {
            UpdateWsClientCountUi();
            await CloseSingleWebSocketAsync(client, "Peer unpaired", CancellationToken.None).ConfigureAwait(false);
        }
    }

    private WebApplication BuildWebApplication(int listenPort)
    {
        WebApplicationBuilder builder = WebApplication.CreateSlimBuilder();
        builder.Logging.ClearProviders();

        builder.WebHost.ConfigureKestrel(options =>
        {
            options.AddServerHeader = false;
            options.Limits.MaxRequestBodySize = MaxSyncBodyBytes;
            options.Listen(IPAddress.Any, listenPort);
        });

        WebApplication app = builder.Build();
        app.UseWebSockets(new WebSocketOptions
        {
            KeepAliveInterval = TimeSpan.FromSeconds(30)
        });

        // Request logging middleware -> Diagnostics page + SQLite
        app.Use(async (context, next) =>
        {
            var sw = Stopwatch.StartNew();
            DateTimeOffset requestTime = DateTimeOffset.UtcNow;

            await next().ConfigureAwait(false);

            sw.Stop();

            string remoteIp = FormatRemoteIp(context.Connection.RemoteIpAddress);
            string method = context.Request.Method;
            string path = context.Request.Path.Value ?? "/";
            int statusCode = context.Response.StatusCode;

            var logEntry = new HttpRequestLogEntry(
                Timestamp: requestTime,
                RemoteIp: remoteIp,
                Method: method,
                Path: path,
                StatusCode: statusCode,
                ElapsedMs: sw.ElapsedMilliseconds);

            _diagnostics.AddHttpRequest(logEntry);

            // S-15: Quick-check /sync/pull and /ping 200 responses only increment in-memory counters;
            // all other non-debug HTTP events enter an in-memory ring buffer flushed in batches every 30s.
            if (!path.StartsWith("/api/v1/debug/", StringComparison.OrdinalIgnoreCase))
            {
                bool isQuickCheck = statusCode == StatusCodes.Status200OK &&
                    (path.Equals("/api/v1/sync/pull", StringComparison.OrdinalIgnoreCase) ||
                     path.Equals("/api/v1/ping", StringComparison.OrdinalIgnoreCase));

                if (isQuickCheck)
                {
                    if (path.Equals("/api/v1/sync/pull", StringComparison.OrdinalIgnoreCase))
                    {
                        Interlocked.Increment(ref _quickPullCounter);
                    }
                }
                else
                {
                    EnqueueBufferedLog(new PendingSpikeEvent(
                        CreatedAtMs: requestTime.ToUnixTimeMilliseconds(),
                        Category: "http",
                        Action: $"{method} {statusCode}",
                        Summary: $"{remoteIp} -> {method} {path} ({statusCode}, {sw.ElapsedMilliseconds}ms)"));
                }
            }
        });

        // GET /api/v1/ping (unauthenticated, exact spec/protocol.md §5.1 contract)
        app.MapGet("/api/v1/ping", (HttpContext context) =>
        {
            var payload = new PingResponse
            {
                App = ProtocolConstants.AppId,
                Protocol = ProtocolConstants.ProtocolVersion,
                DeviceId = _settings.DeviceId,
                DeviceName = _settings.DeviceName,
                Platform = ProtocolConstants.PlatformWindows,
                ServerTime = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
            };

            string json = JsonSerializer.Serialize(payload, ProtocolJsonContext.Default.PingResponse);
            context.Response.StatusCode = StatusCodes.Status200OK;
            context.Response.ContentType = "application/json; charset=utf-8";
            return context.Response.WriteAsync(json);
        });

        // GET /api/v1/calendar.ics?token=<hex> (F-16: read-only localhost ICS subscription, spec/protocol.md §5.8)
        app.MapGet("/api/v1/calendar.ics", async (HttpContext context) =>
        {
            if (!_settings.CalendarSubscriptionEnabled || string.IsNullOrWhiteSpace(_settings.CalendarSubscriptionToken))
            {
                context.Response.StatusCode = StatusCodes.Status404NotFound;
                return;
            }

            IPAddress? remoteIp = context.Connection.RemoteIpAddress;
            if (remoteIp is null || !IPAddress.IsLoopback(remoteIp))
            {
                context.Response.StatusCode = StatusCodes.Status403Forbidden;
                return;
            }

            string provided = context.Request.Query["token"].ToString();
            byte[] expectedBytes = Encoding.UTF8.GetBytes(_settings.CalendarSubscriptionToken);
            byte[] providedBytes = Encoding.UTF8.GetBytes(provided);
            if (providedBytes.Length != expectedBytes.Length ||
                !CryptographicOperations.FixedTimeEquals(providedBytes, expectedBytes))
            {
                context.Response.StatusCode = StatusCodes.Status401Unauthorized;
                return;
            }

            string ics = await _repository.ExportUpcomingIcsAsync(daysAhead: 60, cancellationToken: context.RequestAborted).ConfigureAwait(false);
            context.Response.StatusCode = StatusCodes.Status200OK;
            context.Response.ContentType = "text/calendar; charset=utf-8";
            context.Response.Headers["Cache-Control"] = "no-store";
            await context.Response.WriteAsync(ics, Encoding.UTF8, context.RequestAborted).ConfigureAwait(false);
        });

        // POST /api/v1/pair (encrypted + signed with QR secret, spec/protocol.md §5.2)
        app.MapPost("/api/v1/pair", async (HttpContext context) =>
        {
            byte[]? body = await ReadBodyBytesAsync(context, MaxPairBodyBytes).ConfigureAwait(false);
            if (body is null)
            {
                return;
            }

            SyncHttpResponse response = await _syncProcessor
                .HandlePairAsync(BuildSyncRequest(context, body), context.RequestAborted)
                .ConfigureAwait(false);
            await WriteSyncResponseAsync(context, response).ConfigureAwait(false);
        });

        // POST /api/v1/sync/pull (encrypted + signed with peer secret, spec/protocol.md §5.3)
        app.MapPost("/api/v1/sync/pull", async (HttpContext context) =>
        {
            byte[]? body = await ReadBodyBytesAsync(context, MaxPairBodyBytes).ConfigureAwait(false);
            if (body is null)
            {
                return;
            }

            SyncHttpResponse response = await _syncProcessor
                .HandlePullAsync(BuildSyncRequest(context, body), context.RequestAborted)
                .ConfigureAwait(false);
            await WriteSyncResponseAsync(context, response).ConfigureAwait(false);
        });

        // POST /api/v1/sync/push (encrypted + signed with peer secret, spec/protocol.md §5.4)
        app.MapPost("/api/v1/sync/push", async (HttpContext context) =>
        {
            byte[]? body = await ReadBodyBytesAsync(context, MaxSyncBodyBytes).ConfigureAwait(false);
            if (body is null)
            {
                return;
            }

            SyncHttpResponse response = await _syncProcessor
                .HandlePushAsync(BuildSyncRequest(context, body), context.RequestAborted)
                .ConfigureAwait(false);
            await WriteSyncResponseAsync(context, response).ConfigureAwait(false);
        });

        // GET /api/v1/ws (authenticated WebSocket, spec/protocol.md §5.7)
        app.MapGet("/api/v1/ws", HandleWebSocketEndpointAsync);

#if DEBUG
        // DEBUG-ONLY localhost endpoints to assist automated M0/M2 verification.
        app.MapGet("/api/v1/debug/status", async (HttpContext context) =>
        {
            if (!IsLoopbackRequest(context))
            {
                context.Response.StatusCode = StatusCodes.Status403Forbidden;
                return;
            }

            FirewallStatusSnapshot fw = _firewall.CheckStatus();
            var (serverSeq, digest) = await _repository.ComputeDigestAsync(context.RequestAborted).ConfigureAwait(false);
            IReadOnlyList<SyncPeerRecord> peers = await _database.GetActiveSyncPeersAsync(context.RequestAborted).ConfigureAwait(false);

            var snapshot = new
            {
                serverRunning = IsRunning,
                boundPort = _boundPort,
                deviceId = _settings.DeviceId,
                deviceName = _settings.DeviceName,
                mdnsRegistered = _mdns.IsRegistered,
                mdnsBackend = _mdns.BackendName,
                mdnsStatus = _diagnostics.MdnsStatusText,
                udpDiscoveryListening = _udpDiscovery.IsListening,
                toastRegistered = _notifications.IsRegistered,
                toastStatus = _diagnostics.ToastStatusText,
                trayCreated = _trayIcon.IsCreated,
                trayStatus = _trayIcon.StatusText,
                firewallTcpRule = fw.TcpRuleExists,
                firewallUdpRule = fw.UdpRuleExists,
                firewallSummary = fw.SummaryText,
                firewallProfiles = fw.ActiveProfilesText,
                lanIps = NetworkInfoHelper.GetActiveIpv4Addresses(),
                pairedPeerCount = peers.Count,
                connectedWsClients = _wsClients.Count,
                serverSeq,
                digest,
                lastSyncSummary = _diagnostics.LastSyncSummary
            };

            context.Response.ContentType = "application/json; charset=utf-8";
            await context.Response.WriteAsync(JsonSerializer.Serialize(snapshot), context.RequestAborted).ConfigureAwait(false);
        });

        app.MapPost("/api/v1/debug/pairing-session", async (HttpContext context) =>
        {
            if (!IsLoopbackRequest(context))
            {
                context.Response.StatusCode = StatusCodes.Status403Forbidden;
                return;
            }

            List<string> hosts = NetworkInfoHelper.GetActiveIpv4Addresses()
                .Select(a => a.IpAddress)
                .ToList();
            if (hosts.Count == 0)
            {
                hosts.Add("127.0.0.1");
            }

            int port = _boundPort > 0 ? _boundPort : _settings.SyncPort;
            PairingSession session = _pairingManager.CreateSession(
                _settings.DeviceId,
                _settings.DeviceName,
                hosts,
                port);

            var payload = new
            {
                uri = session.Uri,
                token = session.Token,
                expiresAtMs = session.ExpiresAtMs,
                hosts = session.Hosts,
                port = session.Port
            };

            context.Response.StatusCode = StatusCodes.Status200OK;
            context.Response.ContentType = "application/json; charset=utf-8";
            await context.Response.WriteAsync(JsonSerializer.Serialize(payload), context.RequestAborted).ConfigureAwait(false);
        });

        app.MapPost("/api/v1/debug/toast", async (HttpContext context) =>
        {
            if (!IsLoopbackRequest(context))
            {
                context.Response.StatusCode = StatusCodes.Status403Forbidden;
                return;
            }

            var (ok, reminderId, message) = await _notifications.SendTestReminderAsync(
                title: "待办助手 · 调试验证提醒",
                body: "这是 M0 自动化验证触发的原生 Toast，支持“完成”和“10分钟后”。").ConfigureAwait(false);

            context.Response.StatusCode = ok ? StatusCodes.Status200OK : StatusCodes.Status500InternalServerError;
            context.Response.ContentType = "application/json; charset=utf-8";
            await context.Response.WriteAsync(JsonSerializer.Serialize(new { ok, reminderId, message })).ConfigureAwait(false);
        });
#endif

        return app;
    }

    private async Task HandleWebSocketEndpointAsync(HttpContext context)
    {
        if (!context.WebSockets.IsWebSocketRequest)
        {
            context.Response.StatusCode = StatusCodes.Status400BadRequest;
            context.Response.ContentType = "application/json; charset=utf-8";
            byte[] err = JsonSerializer.SerializeToUtf8Bytes(
                new ErrorResponse { Error = "websocket_required" },
                SyncJsonContext.Default.ErrorResponse);
            await context.Response.Body.WriteAsync(err, context.RequestAborted).ConfigureAwait(false);
            return;
        }

        string pathAndQuery = GetPathAndQuery(context);
        WsAuthResult auth = await _syncProcessor.VerifyWebSocketUpgradeAsync(
            pathAndQuery,
            context.Request.Headers[SyncCrypto.HeaderDevice].FirstOrDefault(),
            context.Request.Headers[SyncCrypto.HeaderTimestamp].FirstOrDefault(),
            context.Request.Headers[SyncCrypto.HeaderSignature].FirstOrDefault(),
            context.RequestAborted).ConfigureAwait(false);

        if (!auth.IsAuthenticated || auth.Peer is null)
        {
            context.Response.StatusCode = auth.FailureStatusCode;
            context.Response.ContentType = "application/json; charset=utf-8";
            if (auth.FailureBody is not null)
            {
                await context.Response.Body.WriteAsync(auth.FailureBody, context.RequestAborted).ConfigureAwait(false);
            }

            return;
        }

        using WebSocket socket = await context.WebSockets.AcceptWebSocketAsync().ConfigureAwait(false);
        var client = new ConnectedWsClient(Guid.NewGuid(), auth.Peer.DeviceId, auth.Peer.DeviceName, socket);

        bool registered = false;
        try
        {
            // S-24: Send hello BEFORE registering in _wsClients so data_changed can NEVER race ahead of hello.
            long currentSeq = await _database.GetCurrentLocalSeqAsync(context.RequestAborted).ConfigureAwait(false);
            var hello = new WsServerMessage
            {
                Type = "hello",
                ServerDeviceId = _settings.DeviceId,
                ServerSeq = currentSeq,
                ServerTime = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
            };
            await SendWsMessageAsync(client, hello, context.RequestAborted).ConfigureAwait(false);

            if (_closing)
            {
                await CloseSingleWebSocketAsync(client, "Server shutting down", CancellationToken.None).ConfigureAwait(false);
                return;
            }

            // S-23: Atomic per-device AddOrUpdate replacement; superseded old socket is closed asynchronously.
            ConnectedWsClient? superseded = null;
            _wsClients.AddOrUpdate(
                client.DeviceId,
                client,
                (_, existing) =>
                {
                    superseded = existing;
                    return client;
                });
            registered = true;
            UpdateWsClientCountUi();

            if (superseded is not null && !ReferenceEquals(superseded, client))
            {
                _ = CloseSingleWebSocketAsync(superseded, "Superseded by newer connection", CancellationToken.None);
            }

            await ReceiveWsLoopAsync(client, context.RequestAborted).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown or client abort.
        }
        catch (WebSocketException ex)
        {
            _logger.LogDebug(ex, "WebSocket disconnected for peer {PeerId}.", client.DeviceId);
        }
        finally
        {
            if (registered)
            {
                // Remove only if this exact instance is still the active entry for client.DeviceId.
                _wsClients.TryRemove(new KeyValuePair<string, ConnectedWsClient>(client.DeviceId, client));
                UpdateWsClientCountUi();
            }

            client.SendGate.Dispose();
        }
    }

    private async Task ReceiveWsLoopAsync(ConnectedWsClient client, CancellationToken cancellationToken)
    {
        byte[] buffer = new byte[4096];
        using var messageStream = new MemoryStream();

        while (client.Socket.State == WebSocketState.Open && !cancellationToken.IsCancellationRequested)
        {
            messageStream.SetLength(0);
            WebSocketReceiveResult result;
            do
            {
                result = await client.Socket.ReceiveAsync(buffer, cancellationToken).ConfigureAwait(false);
                if (result.MessageType == WebSocketMessageType.Close)
                {
                    if (client.Socket.State == WebSocketState.CloseReceived)
                    {
                        await CloseSingleWebSocketAsync(client, "Closed by client", CancellationToken.None)
                            .ConfigureAwait(false);
                    }

                    return;
                }

                if (messageStream.Length + result.Count > MaxWsMessageBytes)
                {
                    await CloseSingleWebSocketAsync(client, "Message too large", CancellationToken.None)
                        .ConfigureAwait(false);
                    return;
                }

                messageStream.Write(buffer, 0, result.Count);
            }
            while (!result.EndOfMessage);

            if (result.MessageType != WebSocketMessageType.Text)
            {
                continue;
            }

            WsClientMessage? msg = null;
            try
            {
                msg = JsonSerializer.Deserialize(
                    messageStream.GetBuffer().AsSpan(0, (int)messageStream.Length),
                    SyncJsonContext.Default.WsClientMessage);
            }
            catch (JsonException)
            {
                // Ignore malformed non-protocol frames.
            }

            if (msg is not null && string.Equals(msg.Type, "ping", StringComparison.OrdinalIgnoreCase))
            {
                var pong = new WsServerMessage
                {
                    Type = "pong",
                    ServerTime = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
                };
                await SendWsMessageAsync(client, pong, cancellationToken).ConfigureAwait(false);
            }
        }
    }

    private async Task BroadcastDataChangedAsync(
        string? originDeviceId,
        CancellationToken cancellationToken = default,
        bool allowWhileClosing = false)
    {
        if ((!allowWhileClosing && _closing) || _wsClients.IsEmpty)
        {
            return;
        }

        long serverSeq;
        try
        {
            serverSeq = await _database.GetCurrentLocalSeqAsync(cancellationToken).ConfigureAwait(false);
        }
        catch
        {
            return;
        }

        string effectiveOrigin = string.IsNullOrWhiteSpace(originDeviceId) ? _settings.DeviceId : originDeviceId;
        var message = new WsServerMessage
        {
            Type = "data_changed",
            ServerSeq = serverSeq,
            ServerTime = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            OriginDeviceId = effectiveOrigin
        };

        byte[] utf8Bytes = JsonSerializer.SerializeToUtf8Bytes(message, SyncJsonContext.Default.WsServerMessage);
        List<Task> tasks = [];
        foreach (ConnectedWsClient client in _wsClients.Values)
        {
            // S-25: Do not echo data_changed back to the originating peer device.
            if (!string.IsNullOrWhiteSpace(originDeviceId) &&
                string.Equals(client.DeviceId, originDeviceId, StringComparison.Ordinal))
            {
                continue;
            }

            tasks.Add(SendRawWsBytesAsync(client, utf8Bytes, cancellationToken));
        }

        if (tasks.Count > 0)
        {
            await Task.WhenAll(tasks).ConfigureAwait(false);
        }
    }

    private static async Task SendWsMessageAsync(
        ConnectedWsClient client,
        WsServerMessage message,
        CancellationToken cancellationToken)
    {
        byte[] bytes = JsonSerializer.SerializeToUtf8Bytes(message, SyncJsonContext.Default.WsServerMessage);
        await SendRawWsBytesAsync(client, bytes, cancellationToken).ConfigureAwait(false);
    }

    private static async Task SendRawWsBytesAsync(
        ConnectedWsClient client,
        byte[] utf8Bytes,
        CancellationToken cancellationToken)
    {
        if (client.Socket.State != WebSocketState.Open)
        {
            return;
        }

        try
        {
            await client.SendGate.WaitAsync(cancellationToken).ConfigureAwait(false);
            try
            {
                if (client.Socket.State == WebSocketState.Open)
                {
                    await client.Socket.SendAsync(
                        new ArraySegment<byte>(utf8Bytes),
                        WebSocketMessageType.Text,
                        endOfMessage: true,
                        cancellationToken).ConfigureAwait(false);
                }
            }
            finally
            {
                client.SendGate.Release();
            }
        }
        catch
        {
            // Disconnected socket will clean up on its receive loop.
        }
    }

    private async Task CloseAllWebSocketsAsync(string reason, CancellationToken cancellationToken)
    {
        List<Task> tasks = [];
        foreach (ConnectedWsClient client in _wsClients.Values)
        {
            tasks.Add(CloseSingleWebSocketAsync(client, reason, cancellationToken));
        }

        await Task.WhenAll(tasks).ConfigureAwait(false);
    }

    private static async Task CloseSingleWebSocketAsync(
        ConnectedWsClient client,
        string reason,
        CancellationToken cancellationToken)
    {
        try
        {
            if (client.Socket.State is WebSocketState.Open or WebSocketState.CloseReceived)
            {
                await client.SendGate.WaitAsync(cancellationToken).ConfigureAwait(false);
                try
                {
                    if (client.Socket.State is WebSocketState.Open or WebSocketState.CloseReceived)
                    {
                        await client.Socket.CloseOutputAsync(
                            WebSocketCloseStatus.NormalClosure,
                            reason,
                            cancellationToken).ConfigureAwait(false);
                    }
                }
                finally
                {
                    client.SendGate.Release();
                }
            }
        }
        catch
        {
            // Ignore close errors on already-aborted sockets.
        }
    }

    private void HookSyncEvents()
    {
        if (_eventsHooked)
        {
            return;
        }

        _eventsHooked = true;
        _repository.SyncDataChanged += OnRepositorySyncDataChanged;
        _syncProcessor.PeerPaired += OnPeerPaired;
        _syncProcessor.RemoteSyncMerged += OnRemoteSyncMerged;
        _syncProcessor.SyncPullServed += OnSyncPullServed;
    }

    private void UnhookSyncEvents()
    {
        if (!_eventsHooked)
        {
            return;
        }

        _eventsHooked = false;
        _repository.SyncDataChanged -= OnRepositorySyncDataChanged;
        _syncProcessor.PeerPaired -= OnPeerPaired;
        _syncProcessor.RemoteSyncMerged -= OnRemoteSyncMerged;
        _syncProcessor.SyncPullServed -= OnSyncPullServed;
    }

    private void OnRepositorySyncDataChanged(object? sender, DataChangedEventArgs e)
    {
        if (_closing)
        {
            return;
        }

        Interlocked.Exchange(ref _lastChangeTimestampMs, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());

        // S-25: 300ms trailing-edge debounce coalescing bursts into a single WS data_changed frame.
        lock (_broadcastLock)
        {
            if (!_hasPendingBroadcast)
            {
                _hasPendingBroadcast = true;
                _pendingBroadcastOrigin = e.OriginDeviceId;
            }
            else if (!string.Equals(_pendingBroadcastOrigin, e.OriginDeviceId, StringComparison.Ordinal))
            {
                // Multiple distinct origins within one burst -> broadcast to everyone.
                _pendingBroadcastOrigin = null;
            }

            _broadcastDebounceTimer?.Change(BroadcastDebounceMs, Timeout.Infinite);
        }
    }

    private void OnBroadcastDebounceElapsed(object? state)
    {
        if (_closing)
        {
            return;
        }

        string? origin;
        lock (_broadcastLock)
        {
            if (!_hasPendingBroadcast)
            {
                return;
            }

            _hasPendingBroadcast = false;
            origin = _pendingBroadcastOrigin;
            _pendingBroadcastOrigin = null;
        }

        _ = Task.Run(() => BroadcastDataChangedAsync(origin));
    }

    private void EnqueueBufferedLog(PendingSpikeEvent ev)
    {
        _pendingLogBuffer.Enqueue(ev);
        while (_pendingLogBuffer.Count > MaxBufferedHttpLogs)
        {
            _pendingLogBuffer.TryDequeue(out _);
        }
    }

    private async Task FlushPendingLogBufferAsync()
    {
        if (_pendingLogBuffer.IsEmpty)
        {
            return;
        }

        var batch = new List<PendingSpikeEvent>(64);
        while (_pendingLogBuffer.TryDequeue(out PendingSpikeEvent? item))
        {
            batch.Add(item);
        }

        if (batch.Count == 0)
        {
            return;
        }

        try
        {
            await _database.InsertSpikeEventsBatchAsync(batch).ConfigureAwait(false);
        }
        catch
        {
            // Ignore transient DB flush errors.
        }
    }

    private void OnPeerPaired(object? sender, PeerPairedEventArgs e)
    {
        string summary = $"{DateTimeOffset.Now:HH:mm:ss} · 已配对 {e.Peer.DeviceName}";
        _ = Task.Run(async () =>
        {
            await RefreshPairedPeerCountAsync(CancellationToken.None).ConfigureAwait(false);
            _diagnostics.RunOnUi(() => _diagnostics.LastSyncSummary = summary);
            try
            {
                SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                    category: "sync",
                    action: "peer_paired",
                    summary: $"新设备完成配对：{e.Peer.DeviceName} ({e.Peer.Platform})",
                    details: $"deviceId={e.Peer.DeviceId}").ConfigureAwait(false);
                _diagnostics.AddSpikeEvent(rec);
            }
            catch
            {
                // Ignore logging errors.
            }
        });
    }

    private void OnRemoteSyncMerged(object? sender, RemoteSyncMergedEventArgs e)
    {
        string summary = $"{DateTimeOffset.Now:HH:mm:ss} · {e.Peer.DeviceName} 推送 {e.AppliedCount} 条变更";
        _diagnostics.RunOnUi(() => _diagnostics.LastSyncSummary = summary);

        _ = Task.Run(async () =>
        {
            try
            {
                SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                    category: "sync",
                    action: "push_merged",
                    summary: $"收到 {e.Peer.DeviceName} 同步推送（应用 {e.AppliedCount} 条）",
                    details: $"seq={e.PrePushServerSeq}->{e.ServerSeq}, digestMatched={e.DigestMatched}").ConfigureAwait(false);
                _diagnostics.AddSpikeEvent(rec);
            }
            catch
            {
                // Ignore logging errors.
            }
        });
    }

    private void OnSyncPullServed(object? sender, SyncPullServedEventArgs e)
    {
        string mode = e.IsFull ? "全量拉取" : "增量拉取";
        string summary = e.ExportedCount > 0
            ? $"{DateTimeOffset.Now:HH:mm:ss} · {e.Peer.DeviceName} {mode} {e.ExportedCount} 条"
            : $"{DateTimeOffset.Now:HH:mm:ss} · {e.Peer.DeviceName} 已同步（无新变更）";
        _diagnostics.RunOnUi(() => _diagnostics.LastSyncSummary = summary);
    }

    private async Task RefreshPairedPeerCountAsync(CancellationToken cancellationToken)
    {
        try
        {
            IReadOnlyList<SyncPeerRecord> peers = await _database.GetActiveSyncPeersAsync(cancellationToken).ConfigureAwait(false);
            _diagnostics.RunOnUi(() => _diagnostics.PairedPeerCount = peers.Count);
        }
        catch
        {
            // Ignore transient read failure.
        }
    }

    private void UpdateWsClientCountUi()
    {
        int count = _wsClients.Count;
        _diagnostics.RunOnUi(() => _diagnostics.ConnectedWsClientCount = count);
    }

    private static SyncHttpRequest BuildSyncRequest(HttpContext context, byte[] body) => new(
        Method: context.Request.Method,
        PathAndQuery: GetPathAndQuery(context),
        DeviceIdHeader: context.Request.Headers[SyncCrypto.HeaderDevice].FirstOrDefault(),
        TimestampHeader: context.Request.Headers[SyncCrypto.HeaderTimestamp].FirstOrDefault(),
        SignatureHeader: context.Request.Headers[SyncCrypto.HeaderSignature].FirstOrDefault(),
        RawBody: body);

    private static string GetPathAndQuery(HttpContext context) =>
        (context.Request.Path.Value ?? "/") +
        (context.Request.QueryString.HasValue ? context.Request.QueryString.Value : string.Empty);

    private static async Task<byte[]?> ReadBodyBytesAsync(HttpContext context, int maxBytes)
    {
        using var ms = new MemoryStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = await context.Request.Body.ReadAsync(buffer, context.RequestAborted).ConfigureAwait(false)) > 0)
        {
            if (ms.Length + read > maxBytes)
            {
                context.Response.StatusCode = StatusCodes.Status413PayloadTooLarge;
                context.Response.ContentType = "application/json; charset=utf-8";
                byte[] err = JsonSerializer.SerializeToUtf8Bytes(
                    new ErrorResponse { Error = "payload_too_large" },
                    SyncJsonContext.Default.ErrorResponse);
                await context.Response.Body.WriteAsync(err, context.RequestAborted).ConfigureAwait(false);
                return null;
            }

            ms.Write(buffer, 0, read);
        }

        return ms.ToArray();
    }

    private static async Task WriteSyncResponseAsync(HttpContext context, SyncHttpResponse response)
    {
        context.Response.StatusCode = response.StatusCode;
        context.Response.ContentType = "application/json; charset=utf-8";
        foreach (KeyValuePair<string, string> header in response.Headers)
        {
            context.Response.Headers[header.Key] = header.Value;
        }

        if (response.Body.Length > 0)
        {
            await context.Response.Body.WriteAsync(response.Body, context.RequestAborted).ConfigureAwait(false);
        }
    }

#if DEBUG
    private static bool IsLoopbackRequest(HttpContext context)
    {
        IPAddress? remoteIp = context.Connection.RemoteIpAddress;
        return remoteIp is not null && IPAddress.IsLoopback(remoteIp);
    }
#endif

    private static int ExtractBoundPort(WebApplication app, int fallbackPort)
    {
        IServer? server = app.Services.GetService<IServer>();
        IServerAddressesFeature? addressesFeature = server?.Features.Get<IServerAddressesFeature>();
        if (addressesFeature is not null)
        {
            foreach (string addr in addressesFeature.Addresses)
            {
                if (Uri.TryCreate(addr, UriKind.Absolute, out Uri? uri) && uri.Port > 0)
                {
                    return uri.Port;
                }
            }
        }

        return fallbackPort;
    }

    private static string FormatRemoteIp(IPAddress? address)
    {
        if (address is null)
        {
            return "unknown";
        }

        return address.IsIPv4MappedToIPv6
            ? address.MapToIPv4().ToString()
            : address.ToString();
    }

    public async ValueTask DisposeAsync()
    {
        await StopAsync(CancellationToken.None).ConfigureAwait(false);
    }
}
