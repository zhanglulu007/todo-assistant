using System.Runtime.InteropServices;
using Microsoft.Extensions.Logging;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Scheduling;

namespace TodoAssistant.App.Services;

/// <summary>
/// Listens for WM_POWERBROADCAST via Win32 window subclassing (comctl32.dll) to detect
/// suspend and resume-from-sleep events, log them to SQLite/Diagnostics, and immediately
/// trigger a scheduler catch-up check.
/// </summary>
public sealed class PowerMonitorService : IDisposable
{
    private const uint WmPowerBroadcast = 0x0218;
    private const nuint PbtApmSuspend = 0x0004;
    private const nuint PbtApmResumeSuspend = 0x0007;
    private const nuint PbtApmResumeAutomatic = 0x0012;
    private const nuint SubclassId = 0x5441; // "TA"

    private readonly IReminderScheduler _scheduler;
    private readonly AppDatabase _database;
    private readonly DiagnosticsState _diagnostics;
    private readonly ILogger<PowerMonitorService> _logger;

    private IntPtr _hwnd;
    private SubclassProc? _subclassProc;
    private bool _attached;

    public event EventHandler? SystemResumed;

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
        _subclassProc = WindowSubclassProc;

        if (SetWindowSubclass(_hwnd, _subclassProc, SubclassId, IntPtr.Zero))
        {
            _attached = true;
            _diagnostics.RunOnUi(() => _diagnostics.LastPowerEventText = "已监听 WM_POWERBROADCAST");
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

        return DefSubclassProc(hWnd, uMsg, wParam, lParam);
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
            _scheduler.TriggerDueCheck();
            _diagnostics.RefreshLanAddresses();
            SystemResumed?.Invoke(this, EventArgs.Empty);
        }

        _ = Task.Run(async () =>
        {
            try
            {
                SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                    category: "power",
                    action: action,
                    summary: label,
                    details: isResume ? "已触发调度器立即检查到期提醒" : null).ConfigureAwait(false);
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
}
