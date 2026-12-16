using System.Runtime.InteropServices;
using Microsoft.Extensions.Logging;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.Services;

/// <summary>
/// I-24 / F-31: Configurable global Win32 hotkey service via RegisterHotKey + comctl32 subclassing.
/// Uses a distinct subclass ID (0x5442) so it never collides with PowerMonitorService (0x5441).
/// </summary>
public sealed class GlobalHotkeyService : IDisposable
{
    private const uint WmHotkey = 0x0312;
    private const int HotkeyId = 0x54A1;
    private const nuint SubclassId = 0x5442;

    private readonly ILogger<GlobalHotkeyService> _logger;

    private IntPtr _hwnd;
    private SubclassProc? _subclassProc;
    private bool _subclassed;
    private bool _hotkeyRegistered;
    private bool _enabled;
    private bool _disposed;
    private HotkeySpec _currentSpec = HotkeySpec.Default;

    public event EventHandler? HotkeyPressed;
    public event EventHandler? StatusChanged;

    public HotkeySpec CurrentSpec => _currentSpec;
    public string ShortcutDisplayText => _currentSpec.ToDisplayString();
    public string? ActiveHintOrNull => _hotkeyRegistered ? _currentSpec.ToDisplayString() : null;
    public bool IsRegistered => _hotkeyRegistered;
    public string StatusText { get; private set; } = "未初始化";

    public void MarkIsolatedMode()
    {
        UpdateStatus("隔离测试模式（未注册系统全局热键）");
    }

    public GlobalHotkeyService(ILogger<GlobalHotkeyService> logger)
    {
        _logger = logger;
    }

    public void Attach(IntPtr hwnd, bool enabled, string? configuredHotkey = null)
    {
        if (_disposed || hwnd == IntPtr.Zero)
        {
            return;
        }

        _hwnd = hwnd;
        if (HotkeySpec.TryParse(configuredHotkey, out HotkeySpec parsed))
        {
            _currentSpec = parsed;
        }

        if (!_subclassed)
        {
            _subclassProc = WindowSubclassProc;
            if (SetWindowSubclass(_hwnd, _subclassProc, SubclassId, IntPtr.Zero))
            {
                _subclassed = true;
            }
            else
            {
                _logger.LogWarning("Failed to attach WM_HOTKEY window subclass.");
                UpdateStatus("窗口消息挂接失败");
                return;
            }
        }

        SetEnabled(enabled);
    }

    public bool SetEnabled(bool enabled)
    {
        _enabled = enabled;

        if (_disposed || _hwnd == IntPtr.Zero)
        {
            UpdateStatus(enabled ? "等待主窗口初始化" : "已关闭");
            return !enabled;
        }

        if (!enabled)
        {
            UnregisterInternal();
            UpdateStatus("已关闭");
            return true;
        }

        if (_hotkeyRegistered)
        {
            UpdateStatus($"已启用（{ShortcutDisplayText}）");
            return true;
        }

        return TryRegisterCurrentSpec();
    }

    /// <summary>
    /// I-24 / F-31: Dynamically updates and tests a new global hotkey combination.
    /// Rolls back to the previous hotkey if Windows reports a conflict.
    /// </summary>
    public (bool Success, string Message) TryUpdateSpec(HotkeySpec newSpec, bool? enabledOverride = null)
    {
        ArgumentNullException.ThrowIfNull(newSpec);
        if (enabledOverride.HasValue)
        {
            _enabled = enabledOverride.Value;
        }

        HotkeySpec previous = _currentSpec;
        bool wasRegistered = _hotkeyRegistered;

        if (!_enabled || _hwnd == IntPtr.Zero)
        {
            _currentSpec = newSpec;
            UpdateStatus(_enabled ? "等待主窗口初始化" : "已关闭");
            return (true, $"已保存快捷键 {newSpec.ToDisplayString()}");
        }

        UnregisterInternal();
        _currentSpec = newSpec;

        if (TryRegisterCurrentSpec())
        {
            return (true, $"全局速记快捷键已更新为 {newSpec.ToDisplayString()}");
        }

        // Conflict: restore previous working hotkey.
        string conflictMsg = $"{newSpec.ToDisplayString()} 已被其他应用占用，已保留原快捷键。";
        _currentSpec = previous;
        if (wasRegistered)
        {
            TryRegisterCurrentSpec();
        }
        else
        {
            UpdateStatus(conflictMsg);
        }

        return (false, conflictMsg);
    }

    private bool TryRegisterCurrentSpec()
    {
        if (RegisterHotKey(_hwnd, HotkeyId, _currentSpec.Win32Modifiers, _currentSpec.VirtualKeyCode))
        {
            _hotkeyRegistered = true;
            UpdateStatus($"已启用（{ShortcutDisplayText}）");
            return true;
        }

        int err = Marshal.GetLastWin32Error();
        _logger.LogWarning("RegisterHotKey({Spec}) failed with Win32 error {Error}.", _currentSpec.ToCanonicalString(), err);
        UpdateStatus($"注册失败（{ShortcutDisplayText} 可能已被其他应用占用）");
        return false;
    }

    private void UnregisterInternal()
    {
        if (_hotkeyRegistered && _hwnd != IntPtr.Zero)
        {
            UnregisterHotKey(_hwnd, HotkeyId);
            _hotkeyRegistered = false;
        }
    }

    private void UpdateStatus(string text)
    {
        StatusText = text;
        StatusChanged?.Invoke(this, EventArgs.Empty);
    }

    private IntPtr WindowSubclassProc(
        IntPtr hWnd,
        uint uMsg,
        nuint wParam,
        nint lParam,
        nuint uIdSubclass,
        IntPtr dwRefData)
    {
        if (uMsg == WmHotkey && (int)wParam == HotkeyId)
        {
            HotkeyPressed?.Invoke(this, EventArgs.Empty);
            return IntPtr.Zero;
        }

        return DefSubclassProc(hWnd, uMsg, wParam, lParam);
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        UnregisterInternal();

        if (_subclassed && _hwnd != IntPtr.Zero && _subclassProc is not null)
        {
            RemoveWindowSubclass(_hwnd, _subclassProc, SubclassId);
            _subclassed = false;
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

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool RegisterHotKey(IntPtr hWnd, int id, uint fsModifiers, uint vk);

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool UnregisterHotKey(IntPtr hWnd, int id);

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
