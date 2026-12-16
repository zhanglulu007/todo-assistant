using System.Drawing;
using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;
using CommunityToolkit.Mvvm.Input;
using H.NotifyIcon;
using H.NotifyIcon.Core;
using Microsoft.UI.Xaml.Controls;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.Services;

/// <summary>
/// S-35 / N-56 / N-57: System tray icon host with:
/// - Automatic retry backoff (5s / 15s / 60s) if Explorer taskbar wasn't ready at login;
/// - TaskbarCreated recreation preserving cached attention/timer counts &amp; quiet hours policy (N-56);
/// - Accurate tooltip showing "静默中（至 HH:mm）" ONLY when currently inside quiet hours window (N-57).
/// </summary>
public sealed class TrayIconService : IDisposable
{
    private static readonly int[] RetryDelaysMs = [5_000, 15_000, 60_000];

    private readonly DiagnosticsState _diagnostics;

    private enum TrayBadgeKind { Normal, Overdue, ActiveTimer }

    private TaskbarIcon? _taskbarIcon;
    private MenuFlyoutItem? _quickAddMenuItem;
    private MenuFlyoutSubItem? _todayTasksSubMenu;
    private MenuFlyoutSubItem? _timersSubMenu;
    private ToggleMenuFlyoutItem? _quietHoursMenuItem;
    private string? _activeHotkeyHint;
    private Timer? _retryTimer;
    private int _retryAttempt;

    private Action? _onOpenWindow;
    private Action? _onLeftClickTray;
    private Action? _onQuickAdd;
    private Action<TaskItem>? _onStartTimer;
    private Action? _onToggleQuietHours;
    private Action? _onExit;

    private IReadOnlyList<TaskItem> _cachedTimerTemplates = [];
    private IReadOnlyList<OccurrenceWithTask> _cachedTodayItems = [];
    private QuietHoursPolicy _quietHoursPolicy = new();
    private int _needsAttentionCount;
    private int _activeTimerCount;
    private TrayBadgeKind _currentBadgeKind = TrayBadgeKind.Normal;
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
        bool quietHoursEnabled = false,
        QuietHoursPolicy? quietHoursPolicy = null,
        Action? onLeftClickTray = null)
    {
        _onOpenWindow = onOpenWindow;
        _onLeftClickTray = onLeftClickTray ?? onOpenWindow;
        _onQuickAdd = onQuickAdd;
        _onStartTimer = onStartTimer;
        _onToggleQuietHours = onToggleQuietHours;
        _onExit = onExit;
        _quietHoursPolicy = quietHoursPolicy ?? new QuietHoursPolicy(Enabled: quietHoursEnabled);

        if (!EnsureCreated())
        {
            ScheduleCreationRetry();
        }
    }

    /// <summary>
    /// S-35 + N-56: Recreates the tray icon when Windows Explorer restarts (TaskbarCreated),
    /// restoring cached attention counts, active timers, timer templates, and quiet-hours toggle.
    /// </summary>
    public void RecreateAfterTaskbarReset()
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

            try
            {
                _taskbarIcon?.Dispose();
            }
            catch
            {
                // Ignore stale handle cleanup errors after explorer crash.
            }
            finally
            {
                _taskbarIcon = null;
                _quickAddMenuItem = null;
                _todayTasksSubMenu = null;
                _timersSubMenu = null;
                _quietHoursMenuItem = null;
            }

            _retryAttempt = 0;
            if (!EnsureCreated())
            {
                ScheduleCreationRetry();
            }
        });
    }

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
            StopRetryTimer();
            return true;
        }

        if (TryCreateTaskbarIcon(Guid.NewGuid(), _onOpenWindow, _onQuickAdd, _onExit, out string? retryError))
        {
            StatusText = "已创建 (H.NotifyIcon.WinUI, fresh GUID)";
            StopRetryTimer();
            return true;
        }

        StatusText = $"托盘暂不可用（无交互式任务栏或 Explorer 未就绪）: {error ?? retryError}";
        System.Diagnostics.Debug.WriteLine($"TrayIconService: {StatusText}");
        return false;
    }

    private void ScheduleCreationRetry()
    {
        if (_disposed || _retryAttempt >= RetryDelaysMs.Length)
        {
            return;
        }

        int delay = RetryDelaysMs[_retryAttempt++];
        _retryTimer?.Dispose();
        _retryTimer = new Timer(_ =>
        {
            _diagnostics.RunOnUi(() =>
            {
                if (_disposed || IsCreated)
                {
                    StopRetryTimer();
                    return;
                }

                if (!EnsureCreated())
                {
                    ScheduleCreationRetry();
                }
            });
        }, null, delay, Timeout.Infinite);
    }

    private void StopRetryTimer()
    {
        _retryTimer?.Dispose();
        _retryTimer = null;
        _retryAttempt = 0;
    }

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

    public void UpdateQuietHoursState(bool enabled) =>
        UpdateQuietHoursPolicy(_quietHoursPolicy with { Enabled = enabled });

    public void UpdateQuietHoursPolicy(QuietHoursPolicy policy)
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

            _quietHoursPolicy = policy;
            if (_quietHoursMenuItem is not null)
            {
                _quietHoursMenuItem.IsChecked = policy.Enabled;
            }

            RefreshToolTipUnsafe();
        });
    }

    public void UpdateHotkeyHint(string? activeHotkeyDisplay)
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

            _activeHotkeyHint = activeHotkeyDisplay;
            if (_quickAddMenuItem is not null)
            {
                _quickAddMenuItem.Text = FormatQuickAddMenuText(_activeHotkeyHint);
            }
        });
    }

    private static string FormatQuickAddMenuText(string? hotkeyDisplay) =>
        string.IsNullOrWhiteSpace(hotkeyDisplay)
            ? "速记"
            : $"速记（{hotkeyDisplay}）";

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
            RefreshToolTipUnsafe();
            RefreshTrayIconBadgeUnsafe();
        });
    }

    /// <summary>
    /// F-09: Updates the "今天待办（N）" tray context submenu with top overdue + today active items.
    /// </summary>
    public void UpdateTodayTasksMenu(IReadOnlyList<OccurrenceWithTask> items)
    {
        if (_disposed) return;

        List<OccurrenceWithTask> snapshot = items?.Take(10).ToList() ?? [];
        _diagnostics.RunOnUi(() =>
        {
            if (_disposed) return;
            _cachedTodayItems = snapshot;
            if (_todayTasksSubMenu is not null)
            {
                PopulateTodayTasksSubMenu(_todayTasksSubMenu, snapshot);
            }
        });
    }

    private void RefreshTrayIconBadgeUnsafe()
    {
        if (_taskbarIcon is null) return;

        TrayBadgeKind next = _needsAttentionCount > 0
            ? TrayBadgeKind.Overdue
            : (_activeTimerCount > 0 ? TrayBadgeKind.ActiveTimer : TrayBadgeKind.Normal);
        if (next == _currentBadgeKind) return;

        _currentBadgeKind = next;
        Icon? nextIcon = CreateStateTrayIcon(next);
        if (nextIcon is not null)
        {
            try
            {
                _taskbarIcon.UpdateIcon(nextIcon);
            }
            catch
            {
                nextIcon.Dispose();
            }
        }
    }

    private void RefreshToolTipUnsafe()
    {
        if (_taskbarIcon is not null)
        {
            _taskbarIcon.ToolTipText = BuildToolTipText(_quietHoursPolicy, _needsAttentionCount, _activeTimerCount);
        }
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
            var leftClickCommand = new RelayCommand(_onLeftClickTray ?? onOpenWindow);
            var quickAddCommand = new RelayCommand(onQuickAdd);
            var toggleQuietHoursCommand = new RelayCommand(() => _onToggleQuietHours?.Invoke());
            var exitCommand = new RelayCommand(onExit);

            var todaySubMenu = new MenuFlyoutSubItem
            {
                Text = "今天待办（0）"
            };
            PopulateTodayTasksSubMenu(todaySubMenu, _cachedTodayItems);

            var timersSubMenu = new MenuFlyoutSubItem
            {
                Text = "一键开始计时"
            };
            PopulateTimerSubMenu(timersSubMenu, _cachedTimerTemplates);

            var quietHoursItem = new ToggleMenuFlyoutItem
            {
                Text = "夜间静默时段",
                IsChecked = _quietHoursPolicy.Enabled,
                Command = toggleQuietHoursCommand
            };

            var menu = new MenuFlyout();
            menu.Items.Add(new MenuFlyoutItem
            {
                Text = "打开待办助手",
                Command = openCommand
            });
            var quickAddMenuItem = new MenuFlyoutItem
            {
                Text = FormatQuickAddMenuText(_activeHotkeyHint),
                Command = quickAddCommand
            };
            menu.Items.Add(quickAddMenuItem);
            menu.Items.Add(todaySubMenu);
            menu.Items.Add(timersSubMenu);
            menu.Items.Add(new MenuFlyoutSeparator());
            menu.Items.Add(quietHoursItem);
            menu.Items.Add(new MenuFlyoutSeparator());
            menu.Items.Add(new MenuFlyoutItem
            {
                Text = "退出",
                Command = exitCommand
            });

            _currentBadgeKind = _needsAttentionCount > 0
                ? TrayBadgeKind.Overdue
                : (_activeTimerCount > 0 ? TrayBadgeKind.ActiveTimer : TrayBadgeKind.Normal);
            icon = CreateStateTrayIcon(_currentBadgeKind);

            tray = new TaskbarIcon
            {
                Id = id,
                // N-56: Restore cached attention & active timer counts on creation/recreation!
                ToolTipText = BuildToolTipText(_quietHoursPolicy, _needsAttentionCount, _activeTimerCount),
                NoLeftClickDelay = true,
                ContextMenuMode = ContextMenuMode.PopupMenu,
                ContextFlyout = menu,
                LeftClickCommand = leftClickCommand,
                DoubleClickCommand = openCommand
            };

            if (icon is not null)
            {
                tray.Icon = icon;
                icon = null;
            }

            tray.ForceCreate(enablesEfficiencyMode: false);

            _quickAddMenuItem = quickAddMenuItem;
            _todayTasksSubMenu = todaySubMenu;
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

    private void PopulateTodayTasksSubMenu(MenuFlyoutSubItem subMenu, IReadOnlyList<OccurrenceWithTask> items)
    {
        subMenu.Text = $"今天待办（{items.Count}）";
        subMenu.Items.Clear();

        if (items.Count == 0)
        {
            subMenu.Items.Add(new MenuFlyoutItem
            {
                Text = "今天暂无待办",
                IsEnabled = false
            });
            return;
        }

        foreach (OccurrenceWithTask item in items.Take(8))
        {
            long? effMs = item.Occurrence.SnoozeUntilMs ?? item.Occurrence.ScheduledAtMs;
            string timeText = effMs.HasValue ? RelativeTimeFormatter.FormatClockTime(effMs.Value) : string.Empty;
            string title = ToastTextHelper.TruncatePreview(item.Task.Title, 24) ?? item.Task.Title;
            subMenu.Items.Add(new MenuFlyoutItem
            {
                Text = string.IsNullOrEmpty(timeText) ? title : $"{title}（{timeText}）",
                Command = new RelayCommand(() => _onOpenWindow?.Invoke())
            });
        }
    }

    private static Icon? CreateStateTrayIcon(TrayBadgeKind badge)
    {
        string icoPath = Path.Combine(AppContext.BaseDirectory, "Assets", "app.ico");
        if (!File.Exists(icoPath))
        {
            return null;
        }

        if (badge == TrayBadgeKind.Normal)
        {
            return new Icon(icoPath);
        }

        try
        {
            using var baseIcon = new Icon(icoPath, 32, 32);
            using Bitmap bmp = baseIcon.ToBitmap();
            using (Graphics g = Graphics.FromImage(bmp))
            {
                g.SmoothingMode = SmoothingMode.AntiAlias;
                if (badge == TrayBadgeKind.Overdue)
                {
                    using var borderBrush = new SolidBrush(Color.FromArgb(255, 255, 255, 255));
                    using var dotBrush = new SolidBrush(Color.FromArgb(255, 255, 59, 48));
                    g.FillEllipse(borderBrush, 18, 18, 13, 13);
                    g.FillEllipse(dotBrush, 19.5f, 19.5f, 10f, 10f);
                }
                else if (badge == TrayBadgeKind.ActiveTimer)
                {
                    using var bgBrush = new SolidBrush(Color.FromArgb(255, 255, 255, 255));
                    using var ringPen = new Pen(Color.FromArgb(255, 255, 149, 0), 3.0f);
                    g.FillEllipse(bgBrush, 17, 17, 14, 14);
                    g.DrawEllipse(ringPen, 19.5f, 19.5f, 9f, 9f);
                }
            }

            IntPtr hIcon = bmp.GetHicon();
            try
            {
                using Icon wrapped = Icon.FromHandle(hIcon);
                return (Icon)wrapped.Clone();
            }
            finally
            {
                DestroyIcon(hIcon);
            }
        }
        catch
        {
            return new Icon(icoPath);
        }
    }

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool DestroyIcon(IntPtr hIcon);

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

    /// <summary>
    /// N-57: Shows "静默中（至 HH:mm）" ONLY when the current local time is actively inside the quiet-hours window.
    /// </summary>
    public static string BuildToolTipText(
        QuietHoursPolicy quietHoursPolicy,
        int needsAttentionCount = 0,
        int activeTimerCount = 0,
        long? nowMs = null,
        string? timezone = null)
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

        long now = nowMs ?? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tz = string.IsNullOrWhiteSpace(timezone)
            ? TimeZoneHelper.GetDefaultIanaTimeZoneId()
            : timezone;
        if (quietHoursPolicy.Enabled && QuietHoursEngine.IsInQuietHours(now, tz, quietHoursPolicy))
        {
            long endMs = QuietHoursEngine.ComputeQuietHoursEndMs(now, tz, quietHoursPolicy);
            DateTimeOffset endZoned = TimeZoneHelper.UtcMsToZoned(endMs, TimeZoneHelper.ResolveTimeZone(tz));
            parts.Add($"静默中（至 {endZoned.Hour:D2}:{endZoned.Minute:D2}）");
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
        StopRetryTimer();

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
            _quickAddMenuItem = null;
            _timersSubMenu = null;
            _quietHoursMenuItem = null;
        }
    }
}
