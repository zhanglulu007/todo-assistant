using System.Diagnostics;
using System.Net;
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

namespace TodoAssistant.App.Services;

/// <summary>
/// Embedded Kestrel HTTP server hosting the TodoAssistant LAN sync API and managing
/// mDNS advertisement once the listening port is bound.
/// </summary>
public sealed class LanSyncServerService : IHostedService, IAsyncDisposable
{
    private readonly AppSettings _settings;
    private readonly DiagnosticsState _diagnostics;
    private readonly AppDatabase _database;
    private readonly MdnsAdvertiserService _mdns;
    private readonly NotificationService _notifications;
    private readonly FirewallService _firewall;
    private readonly TrayIconService _trayIcon;
    private readonly ILogger<LanSyncServerService> _logger;

    private WebApplication? _webApp;
    private int _boundPort;

    public int BoundPort => _boundPort;
    public bool IsRunning => _webApp is not null;

    public LanSyncServerService(
        AppSettings settings,
        DiagnosticsState diagnostics,
        AppDatabase database,
        MdnsAdvertiserService mdns,
        NotificationService notifications,
        FirewallService firewall,
        TrayIconService trayIcon,
        ILogger<LanSyncServerService> logger)
    {
        _settings = settings;
        _diagnostics = diagnostics;
        _database = database;
        _mdns = mdns;
        _notifications = notifications;
        _firewall = firewall;
        _trayIcon = trayIcon;
        _logger = logger;
    }

    public async Task StartAsync(CancellationToken cancellationToken)
    {
        _diagnostics.RefreshLanAddresses();

        int preferredPort = _settings.SyncPort > 0
            ? _settings.SyncPort
            : ProtocolConstants.DefaultHttpPort;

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

        string statusText = usedFallbackPort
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

        // Advertise actual bound port via mDNS.
        await _mdns.StartAdvertisingAsync(
            _settings.DeviceId,
            _settings.DeviceName,
            _boundPort,
            forceFallback: false,
            cancellationToken: cancellationToken).ConfigureAwait(false);
    }

    public async Task StopAsync(CancellationToken cancellationToken)
    {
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
        });
    }

    private WebApplication BuildWebApplication(int listenPort)
    {
        WebApplicationBuilder builder = WebApplication.CreateSlimBuilder();
        builder.Logging.ClearProviders();

        builder.WebHost.ConfigureKestrel(options =>
        {
            options.AddServerHeader = false;
            options.Listen(IPAddress.Any, listenPort);
        });

        WebApplication app = builder.Build();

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

            // Persist non-debug requests to SQLite spike_event_log
            if (!path.StartsWith("/api/v1/debug/", StringComparison.OrdinalIgnoreCase))
            {
                _ = Task.Run(async () =>
                {
                    try
                    {
                        SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                            category: "http",
                            action: $"{method} {statusCode}",
                            summary: $"{remoteIp} -> {method} {path} ({statusCode}, {sw.ElapsedMilliseconds}ms)").ConfigureAwait(false);
                        _diagnostics.AddSpikeEvent(rec);
                    }
                    catch
                    {
                        // Ignore DB logging failures in middleware background task.
                    }
                });
            }
        });

        // GET /api/v1/ping (exact spec/protocol.md contract)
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

#if DEBUG
        // DEBUG-ONLY localhost endpoints to assist automated M0 verification.
        app.MapGet("/api/v1/debug/status", (HttpContext context) =>
        {
            if (!IsLoopbackRequest(context))
            {
                context.Response.StatusCode = StatusCodes.Status403Forbidden;
                return Task.CompletedTask;
            }

            FirewallStatusSnapshot fw = _firewall.CheckStatus();
            var snapshot = new
            {
                serverRunning = IsRunning,
                boundPort = _boundPort,
                deviceId = _settings.DeviceId,
                deviceName = _settings.DeviceName,
                mdnsRegistered = _mdns.IsRegistered,
                mdnsBackend = _mdns.BackendName,
                mdnsStatus = _diagnostics.MdnsStatusText,
                toastRegistered = _notifications.IsRegistered,
                toastStatus = _diagnostics.ToastStatusText,
                trayCreated = _trayIcon.IsCreated,
                trayStatus = _trayIcon.StatusText,
                firewallTcpRule = fw.TcpRuleExists,
                firewallUdpRule = fw.UdpRuleExists,
                firewallSummary = fw.SummaryText,
                firewallProfiles = fw.ActiveProfilesText,
                lanIps = NetworkInfoHelper.GetActiveIpv4Addresses()
            };

            context.Response.ContentType = "application/json; charset=utf-8";
            return context.Response.WriteAsync(JsonSerializer.Serialize(snapshot));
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

    private static bool IsLoopbackRequest(HttpContext context)
    {
        IPAddress? remoteIp = context.Connection.RemoteIpAddress;
        return remoteIp is not null && IPAddress.IsLoopback(remoteIp);
    }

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
