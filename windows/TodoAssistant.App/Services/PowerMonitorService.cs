using System.Diagnostics;
using System.Runtime.InteropServices;
using Microsoft.Extensions.Logging;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Scheduling;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.Services;

/// <summary>
/// S-34 / S-35 / S-38: Window-message monitor attached to the main HWND providing:
/// 1) WM_POWERBROADCAST + RegisterSuspendResumeNotification (S0ix Modern Standby);
/// 2) 60s wall-clock jump detector fallback when OS suspends without firing WM_POWERBROADCAST;
/// 3) TaskbarCreated detection for automatic tray icon recreation after Explorer restart;
/// 4) WM_DPICHANGED notifications for dynamic minimum window sizing across monitors.
/// </summary>
public sealed class PowerMonitorService : IPowerEvents, IDisposable
{
    private const uint WmPowerBroadcast = 0x0218;
    private const uint WmDpiChanged = 0x02E0;
    private const nuint PbtApmSuspend = 0x0004;
    private const nuint PbtApmResumeSuspend = 0x0007;
    private const nuint PbtApmResumeAutomatic = 0x0012;
    private const uint DeviceNotifyWindowHandle = 0x00000000;
    private const nuint SubclassId = 0x5441; // "TA"
    private const int ClockCheckPeriodMs = 30_000;
    private const long WallClockJumpThresholdMs = 60_000;

    private readonly IReminderScheduler _scheduler;
    private readonly AppDatabase _database;
    private readonly DiagnosticsState _diagnostics;
    private readonly ILogger<PowerMonitorService> _logger;

    private IntPtr _hwnd;
    private IntPtr _suspendResumeHandle;
    private uint _wmTaskbarCreated;
    private uint _wmTaskbarButtonCreated;
    private SubclassProc? _subclassProc;
    private Timer? _clockJumpTimer;
    private long _lastWallUtcMs;
    private long _lastMonoTicks;
    private long _lastResumeSignaledUtcMs;
    private bool _attached;

    public event EventHandler? SystemResumed;
    public event EventHandler? TaskbarCreated;
    public event EventHandler? TaskbarButtonCreated;
    public event EventHandler<uint>? DpiChanged;

    public PowerMonitorService(
        IReminderScheduler scheduler,
        AppDatabase database,
        DiagnosticsState diagnostics,
        ILogger<PowerMonitorService> logger)
    {
        _scheduler = scheduler;
        _database = database;
        _diagnostics = diagnostics;
        _logger = logger;
    }

    public void Attach(IntPtr hwnd)
    {
        if (_attached || hwnd == IntPtr.Zero)
        {
            return;
        }

        _hwnd = hwnd;
        _wmTaskbarCreated = RegisterWindowMessageW("TaskbarCreated");
        _wmTaskbarButtonCreated = RegisterWindowMessageW("TaskbarButtonCreated");
        _subclassProc = WindowSubclassProc;

        if (SetWindowSubclass(_hwnd, _subclassProc, SubclassId, IntPtr.Zero))
        {
            _attached = true;

            // S-34: Register for Modern Standby (S0ix) suspend/resume delivery on this HWND.
            try
            {
                _suspendResumeHandle = RegisterSuspendResumeNotification(_hwnd, DeviceNotifyWindowHandle);
            }
            catch (Exception ex)
            {
                _logger.LogDebug(ex, "RegisterSuspendResumeNotification unavailable on this OS build.");
                _suspendResumeHandle = IntPtr.Zero;
            }

            // S-34: Wall-clock jump detector fallback (detects >60s sleep/clock shift even if S0ix skipped broadcast).
            _lastWallUtcMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            _lastMonoTicks = Stopwatch.GetTimestamp();
            _clockJumpTimer = new Timer(OnClockJumpCheck, null, ClockCheckPeriodMs, ClockCheckPeriodMs);

            string modeLabel = _suspendResumeHandle != IntPtr.Zero
                ? "已监听 WM_POWERBROADCAST + Modern Standby"
                : "已监听 WM_POWERBROADCAST + 时钟跳变兜底";
            _diagnostics.RunOnUi(() => _diagnostics.LastPowerEventText = modeLabel);
        }
        else
        {
            _logger.LogWarning("Failed to attach WM_POWERBROADCAST window subclass.");
        }
    }

    private IntPtr WindowSubclassProc(
        IntPtr hWnd,
        uint uMsg,
        nuint wParam,
        nint lParam,
        nuint uIdSubclass,
        IntPtr dwRefData)
    {
        if (uMsg == WmPowerBroadcast)
        {
            HandlePowerBroadcast(wParam);
        }
        else if (_wmTaskbarCreated != 0 && uMsg == _wmTaskbarCreated)
        {
            TaskbarCreated?.Invoke(this, EventArgs.Empty);
        }
        else if (_wmTaskbarButtonCreated != 0 && uMsg == _wmTaskbarButtonCreated)
        {
            TaskbarButtonCreated?.Invoke(this, EventArgs.Empty);
        }
        else if (uMsg == WmDpiChanged)
        {
            uint newDpi = (uint)(wParam & 0xFFFF);
            if (newDpi > 0)
            {
                DpiChanged?.Invoke(this, newDpi);
            }
        }

        return DefSubclassProc(hWnd, uMsg, wParam, lParam);
    }

    private void OnClockJumpCheck(object? state)
    {
        long nowWallMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        long nowMonoTicks = Stopwatch.GetTimestamp();

        long prevWallMs = Interlocked.Exchange(ref _lastWallUtcMs, nowWallMs);
        long prevMonoTicks = Interlocked.Exchange(ref _lastMonoTicks, nowMonoTicks);

        long wallDeltaMs = nowWallMs - prevWallMs;
        double monoDeltaMs = (nowMonoTicks - prevMonoTicks) * 1000.0 / Stopwatch.Frequency;

        // Detect either deep sleep (timer delayed > 60s beyond expected 30s period) or wall-clock jump > 60s.
        bool sleepOrJumpDetected =
            wallDeltaMs > ClockCheckPeriodMs + WallClockJumpThresholdMs ||
            Math.Abs(wallDeltaMs - monoDeltaMs) > WallClockJumpThresholdMs;

        if (!sleepOrJumpDetected)
        {
            return;
        }

        // Skip if a real WM_POWERBROADCAST resume already signaled within the last 10 seconds
        // (guard >= 0 so backward wall-clock jumps are never suppressed).
        long lastResume = Interlocked.Read(ref _lastResumeSignaledUtcMs);
        long sinceLastResume = nowWallMs - lastResume;
        if (sinceLastResume >= 0 && sinceLastResume < 10_000L)
        {
            return;
        }

        Interlocked.Exchange(ref _lastResumeSignaledUtcMs, nowWallMs);
        string label = $"检测到系统休眠或时钟跳变 ({wallDeltaMs / 1000}s)";
        string timestampText = $"{DateTimeOffset.Now:HH:mm:ss} · {label}";
        _diagnostics.RunOnUi(() => _diagnostics.LastPowerEventText = timestampText);

        SystemResumed?.Invoke(this, EventArgs.Empty);
        _ = Task.Run(() => _diagnostics.RefreshLanAddresses());

        _ = Task.Run(async () =>
        {
            try
            {
                SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                    category: "power",
                    action: "clock_jump_resume",
                    summary: label,
                    details: $"wallDeltaMs={wallDeltaMs}, monoDeltaMs={(long)monoDeltaMs}").ConfigureAwait(false);
                _diagnostics.AddSpikeEvent(rec);
            }
            catch (Exception ex)
            {
                _logger.LogDebug(ex, "Failed to persist clock jump event.");
            }
        });
    }

    private void HandlePowerBroadcast(nuint wParam)
    {
        string? action = wParam switch
        {
            PbtApmSuspend => "suspend",
            PbtApmResumeAutomatic => "resume_automatic",
            PbtApmResumeSuspend => "resume_suspend",
            _ => null
        };

        if (action is null)
        {
            return;
        }

        string label = wParam switch
        {
            PbtApmSuspend => "系统即将进入睡眠 (PBT_APMSUSPEND)",
            PbtApmResumeAutomatic => "系统已从睡眠自动唤醒 (PBT_APMRESUMEAUTOMATIC)",
            PbtApmResumeSuspend => "系统已从睡眠唤醒 (PBT_APMRESUMESUSPEND)",
            _ => action
        };

        string timestampText = $"{DateTimeOffset.Now:HH:mm:ss} · {label}";
        _diagnostics.RunOnUi(() => _diagnostics.LastPowerEventText = timestampText);

        bool isResume = wParam is PbtApmResumeAutomatic or PbtApmResumeSuspend;
        if (isResume)
        {
            Interlocked.Exchange(ref _lastResumeSignaledUtcMs, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
            // S-04: Raise SystemResumed FIRST so ReminderOrchestratorService runs coalesced HandleCatchUpAsync
            // before InAppReminderScheduler.TriggerDueCheck() fires individual due reminders.
            SystemResumed?.Invoke(this, EventArgs.Empty);
            _ = Task.Run(() => _diagnostics.RefreshLanAddresses());
        }

        _ = Task.Run(async () =>
        {
            try
            {
                SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                    category: "power",
                    action: action,
                    summary: label,
                    details: isResume ? "已触发唤醒补发与调度器检查" : null).ConfigureAwait(false);
                _diagnostics.AddSpikeEvent(rec);
            }
            catch (Exception ex)
            {
                _logger.LogDebug(ex, "Failed to persist power event.");
            }
        });
    }

    public void Dispose()
    {
        _clockJumpTimer?.Dispose();
        _clockJumpTimer = null;

        if (_suspendResumeHandle != IntPtr.Zero)
        {
            try
            {
                UnregisterSuspendResumeNotification(_suspendResumeHandle);
            }
            catch
            {
                // Ignore unregister failures during shutdown.
            }

            _suspendResumeHandle = IntPtr.Zero;
        }

        if (_attached && _hwnd != IntPtr.Zero && _subclassProc is not null)
        {
            RemoveWindowSubclass(_hwnd, _subclassProc, SubclassId);
            _attached = false;
            _subclassProc = null;
        }
    }

    [UnmanagedFunctionPointer(CallingConvention.Winapi)]
    private delegate IntPtr SubclassProc(
        IntPtr hWnd,
        uint uMsg,
        nuint wParam,
        nint lParam,
        nuint uIdSubclass,
        IntPtr dwRefData);

    [DllImport("comctl32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetWindowSubclass(
        IntPtr hWnd,
        SubclassProc pfnSubclass,
        nuint uIdSubclass,
        IntPtr dwRefData);

    [DllImport("comctl32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool RemoveWindowSubclass(
        IntPtr hWnd,
        SubclassProc pfnSubclass,
        nuint uIdSubclass);

    [DllImport("comctl32.dll")]
    private static extern IntPtr DefSubclassProc(
        IntPtr hWnd,
        uint uMsg,
        nuint wParam,
        nint lParam);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr RegisterSuspendResumeNotification(IntPtr hRecipient, uint flags);

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool UnregisterSuspendResumeNotification(IntPtr handle);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern uint RegisterWindowMessageW(string lpString);
}
