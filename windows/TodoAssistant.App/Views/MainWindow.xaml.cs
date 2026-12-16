using System.Runtime.InteropServices;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media.Animation;
using Microsoft.UI.Xaml.Media.Imaging;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Settings;
using Windows.Graphics;
using Windows.System;
using WinRT.Interop;

namespace TodoAssistant.App.Views;

public sealed partial class MainWindow : Window
{
    private readonly IntPtr _hwnd;
    private readonly AppWindow _appWindow;
    private readonly PowerMonitorService _powerMonitor;
    private readonly DiagnosticsState _diagnostics;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly ReminderOrchestratorService _orchestrator;
    private readonly DialogService _dialogService;

    private readonly DispatcherTimer _bannerAutoDismissTimer;
    private readonly DispatcherTimer _trayMemoryTrimTimer;
    private Func<Task>? _pendingBannerAction;
    private string _currentPageTag = "today";
    private bool _hasActivated;
    private bool _forceClosing;
    private bool _suppressNavSelection;
    private bool _isUserVisible;
    private bool _pageUnloadedForTray;

    public IntPtr WindowHandle => _hwnd;

    /// <summary>
    /// S-13 / N-43: True when the main window is visible to the user; false when hidden to system tray.
    /// </summary>
    public bool IsUserVisible => _isUserVisible;

    public event EventHandler<bool>? UserVisibilityChanged;

    /// <summary>
    /// Returns true if the application is genuinely exiting; false means hide to tray.
    /// </summary>
    public event Func<bool>? ClosingToTrayRequested;

    public MainWindow(
        DiagnosticsState diagnostics,
        PowerMonitorService powerMonitor,
        bool deferInitialNavigation = false)
    {
        _diagnostics = diagnostics;
        _powerMonitor = powerMonitor;
        _repository = App.Services.GetRequiredService<TodoRepository>();
        _settings = App.Services.GetRequiredService<AppSettings>();
        _orchestrator = App.Services.GetRequiredService<ReminderOrchestratorService>();
        _dialogService = App.Services.GetRequiredService<DialogService>();

        InitializeComponent();

        _hwnd = WindowNative.GetWindowHandle(this);
        WindowId windowId = Win32Interop.GetWindowIdFromWindow(_hwnd);
        _appWindow = AppWindow.GetFromWindowId(windowId);

        Title = "待办助手";
        ExtendsContentIntoTitleBar = true;
        if (AppWindowTitleBar.IsCustomizationSupported())
        {
            _appWindow.TitleBar.PreferredHeightOption = TitleBarHeightOption.Tall;
        }

        SetTitleBar(TitleBarDragArea);

        string icoPath = Path.Combine(AppContext.BaseDirectory, "Assets", "app.ico");
        if (File.Exists(icoPath))
        {
            _appWindow.SetIcon(icoPath);
        }

        string pngPath = Path.Combine(AppContext.BaseDirectory, "Assets", "app.png");
        if (File.Exists(pngPath))
        {
            TitleBarIcon.Source = new BitmapImage(new Uri(pngPath));
        }

        ContentFrame.NavigationFailed += OnContentFrameNavigationFailed;

        ConfigureMinimumSize();
        ResizeForDpi(1140, 780);
        UpdateTitleBarInsets();

        _appWindow.Closing += OnAppWindowClosing;
        _appWindow.Changed += OnAppWindowChanged;
        SizeChanged += (_, _) => UpdateTitleBarInsets();
        RootGrid.ActualThemeChanged += (_, _) =>
            ThemeResourceLookup.ApplyTitleBarCaptionColors(_appWindow, RootGrid.ActualTheme);
        Closed += OnWindowClosed;

        _bannerAutoDismissTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(4500) };
        _bannerAutoDismissTimer.Tick += (_, _) =>
        {
            _bannerAutoDismissTimer.Stop();
            ShellInfoBar.IsOpen = false;
        };

        // S-17: After 5 minutes hidden in tray, release heavy page tree and trim working set.
        _trayMemoryTrimTimer = new DispatcherTimer { Interval = TimeSpan.FromMinutes(5) };
        _trayMemoryTrimTimer.Tick += (_, _) =>
        {
            _trayMemoryTrimTimer.Stop();
            if (!_isUserVisible)
            {
                TrimMemoryWhileHidden();
            }
        };

        _powerMonitor.Attach(_hwnd);
        _powerMonitor.DpiChanged += OnMonitorDpiChanged;
        _orchestrator.RemindersUpdated += OnRemindersUpdated;

        // Navigate to Today page by default without triggering duplicate selection navigation.
        _suppressNavSelection = true;
        try
        {
            NavView.SelectedItem = TodayNavItem;
        }
        finally
        {
            _suppressNavSelection = false;
        }

        if (!deferInitialNavigation)
        {
            NavigateTo("today", useTransition: false);
        }
        else
        {
            _pageUnloadedForTray = true;
            TrimProcessWorkingSet();
        }

        _ = RefreshNavBadgesAsync();
    }

    public void ApplyTheme(ElementTheme theme)
    {
        RootGrid.RequestedTheme = theme;
        ThemeResourceLookup.ApplyTitleBarCaptionColors(_appWindow, RootGrid.ActualTheme);
    }

    public static void ShowGlobalBanner(
        string message,
        string? title = null,
        InfoBarSeverity severity = InfoBarSeverity.Informational,
        string? actionLabel = null,
        Func<Task>? actionCallback = null,
        int autoDismissMs = 4500)
    {
        App.MainWindowInstance?.ShowBanner(message, title, severity, actionLabel, actionCallback, autoDismissMs);
    }

    public void ShowBanner(
        string message,
        string? title = null,
        InfoBarSeverity severity = InfoBarSeverity.Informational,
        string? actionLabel = null,
        Func<Task>? actionCallback = null,
        int autoDismissMs = 4500)
    {
        _diagnostics.RunOnUi(() =>
        {
            _bannerAutoDismissTimer.Stop();
            _pendingBannerAction = actionCallback;

            ShellInfoBar.Title = title ?? string.Empty;
            ShellInfoBar.Message = message;
            ShellInfoBar.Severity = severity;

            if (!string.IsNullOrWhiteSpace(actionLabel) && actionCallback is not null)
            {
                ShellInfoBarActionButton.Content = actionLabel;
                ShellInfoBarActionButton.Visibility = Visibility.Visible;
            }
            else
            {
                ShellInfoBarActionButton.Visibility = Visibility.Collapsed;
            }

            ShellInfoBar.IsOpen = true;
            MotionHelper.AnimateFadeSlideIn(ShellInfoBar, offsetY: -8, durationMs: 200);

            if (autoDismissMs > 0)
            {
                int effectiveMs = actionCallback is not null ? Math.Max(autoDismissMs, 6000) : autoDismissMs;
                _bannerAutoDismissTimer.Interval = TimeSpan.FromMilliseconds(effectiveMs);
                _bannerAutoDismissTimer.Start();
            }
        });
    }

    private void ShellInfoBar_Closed(InfoBar sender, InfoBarClosedEventArgs args)
    {
        _bannerAutoDismissTimer.Stop();
        _pendingBannerAction = null;
        ShellInfoBarActionButton.Visibility = Visibility.Collapsed;
    }

    private void ShellInfoBarActionButton_Click(object sender, RoutedEventArgs e)
    {
        Func<Task>? callback = _pendingBannerAction;
        _pendingBannerAction = null;
        _bannerAutoDismissTimer.Stop();
        ShellInfoBar.IsOpen = false;

        if (callback is not null)
        {
            UiSafe.Run(callback, "执行横幅操作");
        }
    }

    public void ShowAndActivate()
    {
        _trayMemoryTrimTimer.Stop();

        if (_pageUnloadedForTray || ContentFrame.Content is null)
        {
            _pageUnloadedForTray = false;
            NavigateTo(_currentPageTag, useTransition: false);
        }

        if (!_hasActivated)
        {
            // WinUI 3 requires Window.Activate() FIRST so DesktopWindowXamlSource attaches and paints cleanly.
            _hasActivated = true;
            Activate();
            _appWindow.Show(activateWindow: true);
            UpdateTitleBarInsets();
            ThemeResourceLookup.ApplyTitleBarCaptionColors(_appWindow, RootGrid.ActualTheme);
        }
        else
        {
            if (IsIconic(_hwnd))
            {
                ShowWindow(_hwnd, SwRestore);
            }
            else
            {
                ShowWindow(_hwnd, SwShow);
            }

            if (_appWindow.Presenter is OverlappedPresenter presenter &&
                presenter.State == OverlappedPresenterState.Minimized)
            {
                presenter.Restore();
            }

            _appWindow.Show(activateWindow: true);
            Activate();
        }

        SetUserVisible(true);

        // Briefly toggle topmost to reliably surface above PowerShell/Explorer when launched or woken from tray.
        SetWindowPos(_hwnd, HwndTopmost, 0, 0, 0, 0, SwpNoMove | SwpNoSize | SwpShowWindow);
        SetWindowPos(_hwnd, HwndNoTopmost, 0, 0, 0, 0, SwpNoMove | SwpNoSize | SwpShowWindow);
        SetForegroundWindow(_hwnd);
    }

    private void SetUserVisible(bool visible)
    {
        if (_isUserVisible == visible)
        {
            return;
        }

        _isUserVisible = visible;
        UserVisibilityChanged?.Invoke(this, visible);
    }

    private void TrimMemoryWhileHidden()
    {
        try
        {
            ContentFrame.Content = null;
            ContentFrame.BackStack.Clear();
            _pageUnloadedForTray = true;
            GC.Collect(2, GCCollectionMode.Aggressive, blocking: false);
            TrimProcessWorkingSet();
        }
        catch
        {
            // Best-effort idle memory reclamation.
        }
    }

    private static void TrimProcessWorkingSet()
    {
        try
        {
            SetProcessWorkingSetSizeEx(GetCurrentProcess(), (nint)(-1), (nint)(-1), 0);
        }
        catch
        {
            // Best-effort OS working set trim.
        }
    }

    private void OnMonitorDpiChanged(object? sender, uint dpi)
    {
        // S-38: Recompute DPI-scaled minimum size & title bar insets when dragged across monitors.
        _diagnostics.RunOnUi(() =>
        {
            ConfigureMinimumSize();
            UpdateTitleBarInsets();
        });
    }

    private void OnAppWindowChanged(AppWindow sender, AppWindowChangedEventArgs args)
    {
        if (args.DidPositionChange || args.DidSizeChange)
        {
            ConfigureMinimumSize();
        }
    }

    public string GetWindowDiagnosticSummary()
    {
        PointInt32 pos = _appWindow.Position;
        SizeInt32 size = _appWindow.Size;
        string presenterState = _appWindow.Presenter is OverlappedPresenter p ? p.State.ToString() : _appWindow.Presenter.Kind.ToString();
        string pageName = ContentFrame.CurrentSourcePageType?.Name ?? "none";
        return $"hwnd=0x{_hwnd.ToInt64():X} visible={_appWindow.IsVisible} win32Visible={IsWindowVisible(_hwnd)} " +
               $"iconic={IsIconic(_hwnd)} pos=({pos.X},{pos.Y}) size=({size.Width}x{size.Height}) " +
               $"presenter={presenterState} page={pageName}";
    }

    private double GetDpiScale()
    {
        if (RootGrid.XamlRoot is { RasterizationScale: > 0 } root)
        {
            return root.RasterizationScale;
        }

        uint dpi = GetDpiForWindow(_hwnd);
        return dpi > 0 ? dpi / 96.0 : 1.0;
    }

    private void ConfigureMinimumSize()
    {
        if (_appWindow.Presenter is OverlappedPresenter presenter)
        {
            double scale = GetDpiScale();
            presenter.PreferredMinimumWidth = (int)Math.Round(860 * scale);
            presenter.PreferredMinimumHeight = (int)Math.Round(620 * scale);
        }
    }

    private void UpdateTitleBarInsets()
    {
        if (!AppWindowTitleBar.IsCustomizationSupported())
        {
            return;
        }

        double scale = GetDpiScale();
        double leftDip = Math.Max(0, _appWindow.TitleBar.LeftInset / scale);
        double rightDip = Math.Max(138, _appWindow.TitleBar.RightInset / scale);

        TitleBarDragArea.Padding = new Thickness(16 + leftDip, 0, 12, 0);
        TitleBarRightSpacer.Width = rightDip;
    }

    private void ResizeForDpi(int logicalWidth, int logicalHeight)
    {
        double scale = GetDpiScale();
        int targetW = (int)Math.Round(logicalWidth * scale);
        int targetH = (int)Math.Round(logicalHeight * scale);

        try
        {
            DisplayArea display = DisplayArea.GetFromWindowId(_appWindow.Id, DisplayAreaFallback.Primary);
            RectInt32 work = display.WorkArea;
            if (work.Width > 0 && work.Height > 0)
            {
                int minW = (int)Math.Round(860 * scale);
                int minH = (int)Math.Round(620 * scale);
                int maxW = Math.Max(minW, work.Width - 60);
                int maxH = Math.Max(minH, work.Height - 60);
                targetW = Math.Clamp(targetW, minW, maxW);
                targetH = Math.Clamp(targetH, minH, maxH);
                _appWindow.Resize(new SizeInt32(targetW, targetH));
                int x = work.X + Math.Max(0, (work.Width - targetW) / 2);
                int y = work.Y + Math.Max(0, (work.Height - targetH) / 2);
                _appWindow.Move(new PointInt32(x, y));
                return;
            }
        }
        catch
        {
            // Fall through to default resize.
        }

        _appWindow.Resize(new SizeInt32(Math.Max(860, targetW), Math.Max(620, targetH)));
    }

    private void OnRemindersUpdated(object? sender, EventArgs e)
    {
        _ = RefreshNavBadgesAsync();
    }

    public async Task RefreshNavBadgesAsync()
    {
        try
        {
            TodayViewData data = await _repository.GetTodayViewAsync().ConfigureAwait(false);
            int overdueCount = data.Overdue.Count;
            int overdueTimerCount = data.Overdue.Count(x => x.Task.TriggerType == TodoAssistant.Core.Models.TriggerType.Timer);
            int activeTimerCount = data.ActiveTimers.Count + overdueTimerCount;
            // N-57: Deduplicate overdue timers so tray tooltip doesn't count the same timer in both buckets.
            int trayAttentionCount = Math.Max(0, overdueCount - overdueTimerCount);

            _diagnostics.RunOnUi(() =>
            {
                OverdueBadge.Value = overdueCount;
                OverdueBadge.Visibility = overdueCount > 0 ? Visibility.Visible : Visibility.Collapsed;

                ActiveTimerBadge.Value = activeTimerCount;
                ActiveTimerBadge.Visibility = activeTimerCount > 0 ? Visibility.Visible : Visibility.Collapsed;
            });

            TrayIconService trayIcon = App.Services.GetRequiredService<TrayIconService>();
            trayIcon.UpdateAttentionCounts(trayAttentionCount, activeTimerCount);
        }
        catch
        {
            // Non-fatal badge update failure.
        }
    }

    private void OnContentFrameNavigationFailed(object sender, NavigationFailedEventArgs e)
    {
        try
        {
            string logPath = Path.Combine(AppPaths.DefaultDataDirectory, "navigation-error.log");
            Directory.CreateDirectory(AppPaths.DefaultDataDirectory);
            File.AppendAllText(logPath, $"[{DateTimeOffset.Now:O}] Page={e.SourcePageType?.FullName} Error={e.Exception}{Environment.NewLine}");
        }
        catch
        {
            // Ignore secondary logging failure.
        }

        ShowBanner($"{e.SourcePageType?.Name}: {e.Exception?.Message}", title: "页面加载失败", severity: InfoBarSeverity.Error, autoDismissMs: 0);
        e.Handled = true;
    }

    public void ShowQuickAddPlaceholder()
    {
        App.ShowQuickAddGlobal();
    }

    public void ForceClose()
    {
        _forceClosing = true;
        Close();
    }

    public void NavigateToTag(string tag)
    {
        NavigationViewItem? targetItem = NavView.MenuItems
            .Concat(NavView.FooterMenuItems)
            .OfType<NavigationViewItem>()
            .FirstOrDefault(i => string.Equals(i.Tag as string, tag, StringComparison.OrdinalIgnoreCase));

        if (targetItem is not null && !ReferenceEquals(NavView.SelectedItem, targetItem))
        {
            _suppressNavSelection = true;
            try
            {
                NavView.SelectedItem = targetItem;
            }
            finally
            {
                _suppressNavSelection = false;
            }
        }

        NavigateTo(tag, useTransition: true);
    }

    private void NavView_SelectionChanged(NavigationView sender, NavigationViewSelectionChangedEventArgs args)
    {
        if (_suppressNavSelection)
        {
            return;
        }

        if (args.SelectedItem is NavigationViewItem item && item.Tag is string tag)
        {
            NavigateTo(tag, useTransition: true);
        }
    }

    private void NavigateTo(string tag, bool useTransition)
    {
        _currentPageTag = tag;
        Type pageType = tag switch
        {
            "today" => typeof(TodayPage),
            "all" => typeof(AllTasksPage),
            "timer" => typeof(TimerPage),
            "ai" => typeof(AiAssistantPage),
            "diagnostics" => typeof(DiagnosticsPage),
            "settings" => typeof(SettingsPage),
            _ => typeof(TodayPage)
        };

        if (ContentFrame.CurrentSourcePageType != pageType)
        {
            NavigationTransitionInfo transition = useTransition
                ? new EntranceNavigationTransitionInfo()
                : new SuppressNavigationTransitionInfo();
            ContentFrame.Navigate(pageType, null, transition);
        }
    }

    private void TitleBarQuickAdd_Click(object sender, RoutedEventArgs e)
    {
        App.ShowQuickAddGlobal();
    }

    private void TitleBarNewTask_Click(object sender, RoutedEventArgs e)
    {
        UiSafe.Run(OpenNewTaskDialogAsync, "新建待办");
    }

    private void ShortcutNav_Invoked(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        string? tag = sender.Key switch
        {
            VirtualKey.Number1 => "today",
            VirtualKey.Number2 => "all",
            VirtualKey.Number3 => "timer",
            VirtualKey.Number4 => "ai",
            VirtualKey.Number5 => "diagnostics",
            VirtualKey.Number6 => "settings",
            _ => null
        };

        if (tag is not null)
        {
            NavigateToTag(tag);
            args.Handled = true;
        }
    }

    private void ShortcutNewTask_Invoked(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        args.Handled = true;
        UiSafe.Run(OpenNewTaskDialogAsync, "新建待办");
    }

    private void ShortcutQuickAdd_Invoked(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        args.Handled = true;
        App.ShowQuickAddGlobal();
    }

    private void ShortcutRefresh_Invoked(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        args.Handled = true;
        UiSafe.Run(RefreshCurrentPageAsync, "刷新页面");
    }

    public async Task OpenNewTaskDialogAsync()
    {
        if (RootGrid.XamlRoot is null)
        {
            return;
        }

        var dialog = new TaskEditorDialog(_repository, _settings);
        ContentDialogResult? result = await _dialogService.ShowAsync(dialog, RootGrid);
        if (result is null)
        {
            return;
        }

        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            await RefreshCurrentPageAsync();
            await RefreshNavBadgesAsync();
            if (dialog.WasSaved)
            {
                ShowBanner("已保存待办。", severity: InfoBarSeverity.Success);
            }
        }
    }

    private async Task RefreshCurrentPageAsync()
    {
        if (ContentFrame.Content is IRefreshablePage refreshable)
        {
            await refreshable.RefreshAsync();
        }

        await RefreshNavBadgesAsync();
    }

    private void OnAppWindowClosing(AppWindow sender, AppWindowClosingEventArgs args)
    {
        bool shouldExit = _forceClosing || (ClosingToTrayRequested?.Invoke() ?? false);
        if (!shouldExit)
        {
            args.Cancel = true;
            _appWindow.Hide();
            SetUserVisible(false);
            _trayMemoryTrimTimer.Stop();
            _trayMemoryTrimTimer.Start();
        }
    }

    private void OnWindowClosed(object sender, WindowEventArgs args)
    {
        _orchestrator.RemindersUpdated -= OnRemindersUpdated;
        _powerMonitor.DpiChanged -= OnMonitorDpiChanged;
        _appWindow.Changed -= OnAppWindowChanged;
        _bannerAutoDismissTimer.Stop();
        _trayMemoryTrimTimer.Stop();
        SetUserVisible(false);
    }

    private const int SwShow = 5;
    private const int SwRestore = 9;
    private const uint SwpNoSize = 0x0001;
    private const uint SwpNoMove = 0x0002;
    private const uint SwpShowWindow = 0x0040;
    private static readonly IntPtr HwndTopmost = new(-1);
    private static readonly IntPtr HwndNoTopmost = new(-2);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetForegroundWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool IsIconic(IntPtr hWnd);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool IsWindowVisible(IntPtr hWnd);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetWindowPos(
        IntPtr hWnd,
        IntPtr hWndInsertAfter,
        int x,
        int y,
        int cx,
        int cy,
        uint uFlags);

    [DllImport("user32.dll")]
    private static extern uint GetDpiForWindow(IntPtr hWnd);

    [DllImport("kernel32.dll")]
    private static extern IntPtr GetCurrentProcess();

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetProcessWorkingSetSizeEx(
        IntPtr hProcess,
        nint dwMinimumWorkingSetSize,
        nint dwMaximumWorkingSetSize,
        uint flags);
}
