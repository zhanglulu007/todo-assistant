using System.Runtime.InteropServices;
using Microsoft.Extensions.Logging;

namespace TodoAssistant.App.Services;

/// <summary>
/// Registers a global Win32 hotkey (Alt+Shift+Space) via RegisterHotKey + comctl32 window subclassing.
/// Uses a distinct subclass ID (0x5442) so it never collides with PowerMonitorService (0x5441).
/// </summary>
public sealed class GlobalHotkeyService : IDisposable
{
    private const uint WmHotkey = 0x0312;
    private const int HotkeyId = 0x54A1;
    private const uint ModAlt = 0x0001;
    private const uint ModShift = 0x0004;
    private const uint ModNoRepeat = 0x4000;
    private const uint VkSpace = 0x20;
    private const nuint SubclassId = 0x5442; // Distinct from PowerMonitorService (0x5441)

    private readonly ILogger<GlobalHotkeyService> _logger;

    private IntPtr _hwnd;
    private SubclassProc? _subclassProc;
    private bool _subclassed;
    private bool _hotkeyRegistered;
    private bool _disposed;

    public event EventHandler? HotkeyPressed;
    public event EventHandler? StatusChanged;

    public string ShortcutDisplayText => "Alt + Shift + Space";
    public bool IsRegistered => _hotkeyRegistered;
    public string StatusText { get; private set; } = "未初始化";

    public GlobalHotkeyService(ILogger<GlobalHotkeyService> logger)
    {
        _logger = logger;
    }

    public void Attach(IntPtr hwnd, bool enabled)
    {
        if (_disposed || hwnd == IntPtr.Zero)
        {
            return;
        }

        _hwnd = hwnd;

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
            UpdateStatus($"已启用 ({ShortcutDisplayText})");
            return true;
        }

        if (RegisterHotKey(_hwnd, HotkeyId, ModAlt | ModShift | ModNoRepeat, VkSpace))
        {
            _hotkeyRegistered = true;
            UpdateStatus($"已启用 ({ShortcutDisplayText})");
            return true;
        }

        int err = Marshal.GetLastWin32Error();
        _logger.LogWarning("RegisterHotKey(Alt+Shift+Space) failed with Win32 error {Error}.", err);
        UpdateStatus($"注册失败（{ShortcutDisplayText} 可能已被其他应用占用，错误码 {err}）");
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
