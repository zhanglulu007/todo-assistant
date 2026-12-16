using System.Diagnostics;
using System.Net.Http.Headers;
using TodoAssistant.Core.Settings;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.Services;

/// <summary>
/// F-17: Lightweight read-only GitHub Releases update checker.
/// - First automatic check runs 24 hours after launch, then every 7 days;
/// - Can be disabled in Settings › 关于 or triggered manually;
/// - Never downloads or silently installs binaries — only opens the release page in the user's browser.
/// </summary>
public sealed class UpdateCheckService : IDisposable
{
    private const string LatestReleaseUrl = "https://api.github.com/repos/zhanglulu007/todo-assistant/releases/latest";
    private static readonly TimeSpan FirstAutoCheckDelay = TimeSpan.FromHours(24);
    private static readonly TimeSpan AutoCheckInterval = TimeSpan.FromDays(7);

    private readonly AppSettings _settings;
    private readonly SettingsStore _settingsStore;
    private readonly DiagnosticsState _diagnostics;
    private readonly HttpClient _httpClient;
    private readonly Lock _syncLock = new();

    private Timer? _timer;
    private int _isChecking;
    private bool _disposed;

    public LatestReleaseInfo? AvailableUpdate { get; private set; }
    public string StatusText { get; private set; } = "尚未检查更新";
    public bool IsChecking => Volatile.Read(ref _isChecking) != 0;

    public event EventHandler? StateChanged;

    public UpdateCheckService(
        AppSettings settings,
        SettingsStore settingsStore,
        DiagnosticsState diagnostics,
        HttpClient httpClient)
    {
        _settings = settings;
        _settingsStore = settingsStore;
        _diagnostics = diagnostics;
        _httpClient = httpClient;

        if (_settings.LastUpdateCheckAtMs > 0)
        {
            StatusText = $"上次检查：{RelativeTimeFormatter.FormatRelativeDateTime(_settings.LastUpdateCheckAtMs)}";
        }
    }

    public void StartBackgroundSchedule()
    {
        if (_disposed || Program.IsIsolatedDataDir)
        {
            return;
        }

        RescheduleTimer();
    }

    public void RescheduleTimer()
    {
        lock (_syncLock)
        {
            _timer?.Dispose();
            _timer = null;

            if (_disposed || Program.IsIsolatedDataDir || !_settings.CheckUpdatesEnabled)
            {
                return;
            }

            TimeSpan due;
            if (_settings.LastUpdateCheckAtMs <= 0)
            {
                // F-17: First auto-check 24h after launch so cold startup never makes unsolicited network calls.
                due = FirstAutoCheckDelay;
            }
            else
            {
                DateTimeOffset lastUtc = DateTimeOffset.FromUnixTimeMilliseconds(_settings.LastUpdateCheckAtMs);
                DateTimeOffset nextUtc = lastUtc + AutoCheckInterval;
                TimeSpan remaining = nextUtc - DateTimeOffset.UtcNow;
                due = remaining <= TimeSpan.FromMinutes(2)
                    ? TimeSpan.FromMinutes(2)
                    : (remaining > AutoCheckInterval ? AutoCheckInterval : remaining);
            }

            _timer = new Timer(_ =>
            {
                _ = Task.Run(async () =>
                {
                    try
                    {
                        await CheckNowAsync(isManual: false).ConfigureAwait(false);
                    }
                    catch
                    {
                        // Background update checks are strictly best-effort.
                    }
                });
            }, null, due, AutoCheckInterval);
        }
    }

    public async Task<(bool Ok, bool HasUpdate, string Message)> CheckNowAsync(
        bool isManual = false,
        CancellationToken ct = default)
    {
        if (_disposed)
        {
            return (false, false, "服务已停止");
        }

        if (Interlocked.CompareExchange(ref _isChecking, 1, 0) != 0)
        {
            return (false, AvailableUpdate is not null, "正在检查更新，请稍候…");
        }

        string previousStatus = StatusText;
        StatusText = "正在检查 GitHub 最新版本…";
        StateChanged?.Invoke(this, EventArgs.Empty);

        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, LatestReleaseUrl);
            req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/vnd.github+json"));
            req.Headers.UserAgent.ParseAdd($"TodoAssistant-Windows/{_diagnostics.AppVersion}");

            using var linkedCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            linkedCts.CancelAfter(TimeSpan.FromSeconds(15));

            using HttpResponseMessage resp = await _httpClient.SendAsync(req, linkedCts.Token).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode)
            {
                string msg = $"检查更新暂不可用（HTTP {(int)resp.StatusCode}），请稍后重试。";
                StatusText = isManual ? msg : previousStatus;
                return (false, AvailableUpdate is not null, msg);
            }

            string json = await resp.Content.ReadAsStringAsync(linkedCts.Token).ConfigureAwait(false);
            if (!UpdateVersionComparer.TryParseGitHubReleaseJson(json, out LatestReleaseInfo? release) || release is null)
            {
                string msg = "未能识别远端发布信息。";
                StatusText = isManual ? msg : previousStatus;
                return (false, AvailableUpdate is not null, msg);
            }

            _settings.LastUpdateCheckAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            if (!Program.IsIsolatedDataDir)
            {
                try { _settingsStore.Save(_settings); } catch { }
            }

            // P2-1: _diagnostics.AppVersion already starts with 'v' (e.g. "v1.6.0"); avoid "vv1.6.0".
            string currentDisplayVer = _diagnostics.AppVersion.StartsWith('v') || _diagnostics.AppVersion.StartsWith('V')
                ? _diagnostics.AppVersion
                : $"v{_diagnostics.AppVersion}";

            if (UpdateVersionComparer.IsNewerVersion(_diagnostics.AppVersion, release.TagName))
            {
                AvailableUpdate = release;
                StatusText = $"发现新版本 {release.TagName}（当前 {currentDisplayVer}）";
                return (true, true, StatusText);
            }

            AvailableUpdate = null;
            StatusText = $"当前已是最新版本（{currentDisplayVer}）";
            return (true, false, StatusText);
        }
        catch (OperationCanceledException)
        {
            string msg = "检查更新超时，请检查网络连接后重试。";
            StatusText = isManual ? msg : previousStatus;
            return (false, AvailableUpdate is not null, msg);
        }
        catch
        {
            string msg = "无法连接到 GitHub 检查更新，请检查网络或代理设置。";
            StatusText = isManual ? msg : previousStatus;
            return (false, AvailableUpdate is not null, msg);
        }
        finally
        {
            Volatile.Write(ref _isChecking, 0);
            StateChanged?.Invoke(this, EventArgs.Empty);
        }
    }

    public bool TryOpenDownloadPage()
    {
        string? url = AvailableUpdate?.HtmlUrl;
        if (string.IsNullOrWhiteSpace(url) ||
            !Uri.TryCreate(url, UriKind.Absolute, out Uri? uri) ||
            !string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        try
        {
            Process.Start(new ProcessStartInfo(uri.AbsoluteUri) { UseShellExecute = true });
            return true;
        }
        catch
        {
            return false;
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        lock (_syncLock)
        {
            _timer?.Dispose();
            _timer = null;
        }
    }
}
