using System.Drawing;
using CommunityToolkit.Mvvm.Input;
using H.NotifyIcon;
using H.NotifyIcon.Core;
using Microsoft.UI.Xaml.Controls;

namespace TodoAssistant.App.Services;

/// <summary>
/// Manages the Windows system tray icon via H.NotifyIcon.WinUI using a native Win32 popup menu
/// so context actions work reliably even when the main window is hidden or started with --background.
/// </summary>
public sealed class TrayIconService : IDisposable
{
    private TaskbarIcon? _taskbarIcon;
    private Action? _onOpenWindow;
    private Action? _onQuickAdd;
    private Action? _onExit;
    private bool _disposed;

    public bool IsCreated => _taskbarIcon is not null && _taskbarIcon.IsCreated;
    public string StatusText { get; private set; } = "未初始化";

    public void Initialize(
        Action onOpenWindow,
        Action onQuickAdd,
        Action onExit)
    {
        _onOpenWindow = onOpenWindow;
        _onQuickAdd = onQuickAdd;
        _onExit = onExit;

        EnsureCreated();
    }

    /// <summary>
    /// Attempts to create the tray icon if it has not been created yet (e.g. if Explorer
    /// taskbar was still starting during Windows login autostart).
    /// </summary>
    public bool EnsureCreated()
    {
        if (_disposed || _onOpenWindow is null || _onQuickAdd is null || _onExit is null)
        {
            return false;
        }

        if (IsCreated)
        {
            return true;
        }

        Guid deterministicId = TrayIcon.CreateUniqueGuidForProcessPath("TodoAssistant.TrayIcon");

        if (TryCreateTaskbarIcon(deterministicId, _onOpenWindow, _onQuickAdd, _onExit, out string? error))
        {
            StatusText = "已创建 (H.NotifyIcon.WinUI)";
            return true;
        }

        // If Windows Shell holds a stale registration for the deterministic GUID, retry once with a fresh GUID.
        if (TryCreateTaskbarIcon(Guid.NewGuid(), _onOpenWindow, _onQuickAdd, _onExit, out string? retryError))
        {
            StatusText = "已创建 (H.NotifyIcon.WinUI, fresh GUID)";
            return true;
        }

        StatusText = $"托盘暂不可用（无交互式任务栏或 Explorer 未就绪）: {error ?? retryError}";
        System.Diagnostics.Debug.WriteLine($"TrayIconService: {StatusText}");
        return false;
    }

    private bool TryCreateTaskbarIcon(
        Guid id,
        Action onOpenWindow,
        Action onQuickAdd,
        Action onExit,
        out string? error)
    {
        TaskbarIcon? tray = null;
        Icon? icon = null;
        try
        {
            var openCommand = new RelayCommand(onOpenWindow);
            var quickAddCommand = new RelayCommand(onQuickAdd);
            var exitCommand = new RelayCommand(onExit);

            var menu = new MenuFlyout();
            menu.Items.Add(new MenuFlyoutItem
            {
                Text = "打开",
                Command = openCommand
            });
            menu.Items.Add(new MenuFlyoutItem
            {
                Text = "快速添加",
                Command = quickAddCommand
            });
            menu.Items.Add(new MenuFlyoutSeparator());
            menu.Items.Add(new MenuFlyoutItem
            {
                Text = "退出",
                Command = exitCommand
            });

            string icoPath = Path.Combine(AppContext.BaseDirectory, "Assets", "app.ico");
            if (File.Exists(icoPath))
            {
                icon = new Icon(icoPath);
            }

            tray = new TaskbarIcon
            {
                Id = id,
                ToolTipText = "待办助手",
                NoLeftClickDelay = true,
                ContextMenuMode = ContextMenuMode.PopupMenu,
                ContextFlyout = menu,
                LeftClickCommand = openCommand
            };

            if (icon is not null)
            {
                // TaskbarIcon takes ownership of the Icon and disposes it when disposed.
                tray.Icon = icon;
                icon = null;
            }

            tray.ForceCreate(enablesEfficiencyMode: false);

            _taskbarIcon = tray;
            error = null;
            return true;
        }
        catch (Exception ex)
        {
            error = ex.Message;
            icon?.Dispose();
            try
            {
                tray?.Dispose();
            }
            catch
            {
                // Ignore cleanup failure.
            }

            return false;
        }
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;

        try
        {
            _taskbarIcon?.Dispose();
        }
        catch
        {
            // Ignore tray cleanup exceptions during exit.
        }
        finally
        {
            _taskbarIcon = null;
        }
    }
}
