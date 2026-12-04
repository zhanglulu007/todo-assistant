using System.Drawing;
using CommunityToolkit.Mvvm.Input;
using H.NotifyIcon;
using H.NotifyIcon.Core;
using Microsoft.UI.Xaml.Controls;
using TodoAssistant.Core.Models;

namespace TodoAssistant.App.Services;

/// <summary>
/// Manages the Windows system tray icon via H.NotifyIcon.WinUI using a native Win32 popup menu
/// so context actions work reliably even when the main window is hidden or started with --background.
/// Supports M3 quick actions: dynamic timer templates submenu and Quiet Hours (DND) toggle.
/// </summary>
public sealed class TrayIconService : IDisposable
{
    private readonly DiagnosticsState _diagnostics;

    private TaskbarIcon? _taskbarIcon;
    private MenuFlyoutSubItem? _timersSubMenu;
    private ToggleMenuFlyoutItem? _quietHoursMenuItem;

    private Action? _onOpenWindow;
    private Action? _onQuickAdd;
    private Action<TaskItem>? _onStartTimer;
    private Action? _onToggleQuietHours;
    private Action? _onExit;

    private IReadOnlyList<TaskItem> _cachedTimerTemplates = [];
    private bool _isQuietHoursEnabled;
    private bool _disposed;

    public bool IsCreated => _taskbarIcon is not null && _taskbarIcon.IsCreated;
    public string StatusText { get; private set; } = "未初始化";

    public TrayIconService(DiagnosticsState diagnostics)
    {
        _diagnostics = diagnostics;
    }

    public void Initialize(
        Action onOpenWindow,
        Action onQuickAdd,
        Action<TaskItem> onStartTimer,
        Action onToggleQuietHours,
        Action onExit,
        bool quietHoursEnabled = false)
    {
        _onOpenWindow = onOpenWindow;
        _onQuickAdd = onQuickAdd;
        _onStartTimer = onStartTimer;
        _onToggleQuietHours = onToggleQuietHours;
        _onExit = onExit;
        _isQuietHoursEnabled = quietHoursEnabled;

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

    /// <summary>
    /// Updates the dynamic "一键开始计时" submenu items safely on the UI thread.
    /// </summary>
    public void UpdateTimerTemplates(IReadOnlyList<TaskItem> templates)
    {
        if (_disposed)
        {
            return;
        }

        List<TaskItem> snapshot = templates?.ToList() ?? [];
        _diagnostics.RunOnUi(() =>
        {
            if (_disposed)
            {
                return;
            }

            _cachedTimerTemplates = snapshot;
            if (_timersSubMenu is not null)
            {
                PopulateTimerSubMenu(_timersSubMenu, snapshot);
            }
        });
    }

    /// <summary>
    /// Syncs the "夜间静默时段" menu toggle and tray tooltip text safely on the UI thread.
    /// </summary>
    public void UpdateQuietHoursState(bool enabled)
    {
        if (_disposed)
        {
            return;
        }

        _diagnostics.RunOnUi(() =>
        {
            if (_disposed)
            {
                return;
            }

            _isQuietHoursEnabled = enabled;
            if (_quietHoursMenuItem is not null)
            {
                _quietHoursMenuItem.IsChecked = enabled;
            }

            if (_taskbarIcon is not null)
            {
                _taskbarIcon.ToolTipText = BuildToolTipText(_isQuietHoursEnabled, _needsAttentionCount, _activeTimerCount);
            }
        });
    }

    private int _needsAttentionCount;
    private int _activeTimerCount;

    /// <summary>
    /// D11: Syncs unified AttentionRules counts into the system tray tooltip.
    /// </summary>
    public void UpdateAttentionCounts(int needsAttentionCount, int activeTimerCount)
    {
        if (_disposed)
        {
            return;
        }

        _diagnostics.RunOnUi(() =>
        {
            if (_disposed)
            {
                return;
            }

            _needsAttentionCount = Math.Max(0, needsAttentionCount);
            _activeTimerCount = Math.Max(0, activeTimerCount);
            if (_taskbarIcon is not null)
            {
                _taskbarIcon.ToolTipText = BuildToolTipText(_isQuietHoursEnabled, _needsAttentionCount, _activeTimerCount);
            }
        });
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
            var toggleQuietHoursCommand = new RelayCommand(() => _onToggleQuietHours?.Invoke());
            var exitCommand = new RelayCommand(onExit);

            var timersSubMenu = new MenuFlyoutSubItem
            {
                Text = "一键开始计时"
            };
            PopulateTimerSubMenu(timersSubMenu, _cachedTimerTemplates);

            var quietHoursItem = new ToggleMenuFlyoutItem
            {
                Text = "夜间静默时段",
                IsChecked = _isQuietHoursEnabled,
                Command = toggleQuietHoursCommand
            };

            var menu = new MenuFlyout();
            menu.Items.Add(new MenuFlyoutItem
            {
                Text = "打开待办助手",
                Command = openCommand
            });
            menu.Items.Add(new MenuFlyoutItem
            {
                Text = "快速添加 (Alt+Shift+Space)",
                Command = quickAddCommand
            });
            menu.Items.Add(timersSubMenu);
            menu.Items.Add(new MenuFlyoutSeparator());
            menu.Items.Add(quietHoursItem);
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
                ToolTipText = BuildToolTipText(_isQuietHoursEnabled),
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

            _timersSubMenu = timersSubMenu;
            _quietHoursMenuItem = quietHoursItem;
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

    private void PopulateTimerSubMenu(MenuFlyoutSubItem subMenu, IReadOnlyList<TaskItem> templates)
    {
        subMenu.Items.Clear();

        if (templates.Count == 0)
        {
            subMenu.Items.Add(new MenuFlyoutItem
            {
                Text = "暂无计时模板",
                IsEnabled = false
            });
            return;
        }

        foreach (TaskItem template in templates)
        {
            TaskItem captured = template;
            int minutes = Math.Max(1, captured.TimerMinutes ?? 1);
            subMenu.Items.Add(new MenuFlyoutItem
            {
                Text = $"{captured.Title} ({minutes} 分钟)",
                Command = new RelayCommand(() => _onStartTimer?.Invoke(captured))
            });
        }
    }

    private static string BuildToolTipText(bool quietHoursEnabled, int needsAttentionCount = 0, int activeTimerCount = 0)
    {
        var parts = new List<string>();
        if (needsAttentionCount > 0)
        {
            parts.Add($"待处理 {needsAttentionCount} 项");
        }
        if (activeTimerCount > 0)
        {
            parts.Add($"计时中 {activeTimerCount}");
        }
        if (quietHoursEnabled)
        {
            parts.Add("夜间静默已开启");
        }
        return parts.Count == 0 ? "待办助手" : $"待办助手 ({string.Join(" · ", parts)})";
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
            _timersSubMenu = null;
            _quietHoursMenuItem = null;
        }
    }
}
