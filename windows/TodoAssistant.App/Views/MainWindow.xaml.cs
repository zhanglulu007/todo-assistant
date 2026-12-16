using System.ComponentModel;
using System.Numerics;
using System.Runtime.InteropServices;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI;
using Microsoft.UI.Input;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media.Animation;
using Microsoft.UI.Xaml.Media.Imaging;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Sync;
using TodoAssistant.Core.Undo;
using TodoAssistant.Presentation;
using Windows.Graphics;
using Windows.System;
using Windows.UI.Core;
using WinRT.Interop;

namespace TodoAssistant.App.Views;

public sealed partial class MainWindow : Window
{
    private const int DefaultLogicalWidth = 1140;
    private const int DefaultLogicalHeight = 780;
    private const int MinLogicalWidth = 860;
    private const int MinLogicalHeight = 620;

    private readonly IntPtr _hwnd;
    private readonly AppWindow _appWindow;
    private readonly PowerMonitorService _powerMonitor;
    private readonly DiagnosticsState _diagnostics;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly SettingsStore _settingsStore;
    private readonly ReminderOrchestratorService _orchestrator;
    private readonly DialogService _dialogService;
    private readonly UndoService _undoService;
    private readonly BannerQueueService _bannerQueue;
    private readonly UpdateCheckService? _updateChecker;

    private readonly DispatcherTimer _bannerTickTimer;
    private readonly DispatcherTimer _trayMemoryTrimTimer;
    private BannerMessage? _activeBanner;
    private int _bannerTotalMs;
    private int _bannerRemainingMs;
    private bool _bannerPaused;
    private string _currentPageTag = "today";
    private bool _hasActivated;
    private bool _forceClosing;
    private bool _suppressNavSelection;
    private bool _isUserVisible;
    private bool _pageUnloadedForTray;

    public IntPtr WindowHandle => _hwnd;
    public bool IsUserVisible => _isUserVisible;
    public string CurrentPageTag => _currentPageTag;

    public event EventHandler<bool>? UserVisibilityChanged;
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
        _settingsStore = App.Services.GetRequiredService<SettingsStore>();
        _orchestrator = App.Services.GetRequiredService<ReminderOrchestratorService>();
        _dialogService = App.Services.GetRequiredService<DialogService>();
        _undoService = App.Services.GetRequiredService<UndoService>();
        _bannerQueue = App.Services.GetRequiredService<BannerQueueService>();
        _updateChecker = App.Services.GetService<UpdateCheckService>();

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
        ShellBannerOverlay.Translation = new Vector3(0, 0, 24);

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
        ContentFrame.Navigated += OnContentFrameNavigated;

        ConfigureMinimumSize();
        RestoreWindowBoundsOrDefault();
        UpdateTitleBarInsets();

        _appWindow.Closing += OnAppWindowClosing;
        _appWindow.Changed += OnAppWindowChanged;
        SizeChanged += (_, _) => UpdateTitleBarInsets();
        RootGrid.PreviewKeyDown += RootGrid_PreviewKeyDown;
        RootGrid.ActualThemeChanged += (_, _) =>
            ThemeResourceLookup.ApplyTitleBarCaptionColors(_appWindow, RootGrid.ActualTheme);
        Closed += OnWindowClosed;

        // I-18: Smooth 50ms tick timer drives banner auto-dismiss & undo countdown bar (pauses on hover/focus).
        _bannerTickTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(50) };
        _bannerTickTimer.Tick += OnBannerTick;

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
        _diagnostics.PropertyChanged += OnDiagnosticsPropertyChanged;
        _bannerQueue.ActiveBannerChanged += OnActiveBannerChanged;
        _undoService.EntryChanged += OnUndoEntryChanged;
        _undoService.UndoCompleted += OnUndoCompleted;
        _undoService.UndoFailed += OnUndoFailed;

        // I-13: Restore last visited page (or default to "today").
        string initialTag = NormalizePageTag(_settings.LastPageTag);
        _currentPageTag = initialTag;
        SelectNavItemByTag(initialTag);

        if (!deferInitialNavigation)
        {
            NavigateTo(initialTag, useTransition: false);
        }
        else
        {
            _pageUnloadedForTray = true;
            TrimProcessWorkingSet();
        }

        UpdateSettingsHealthDot();
        _ = RefreshNavBadgesAsync();
    }

    public void ApplyTheme(ElementTheme theme)
    {
        RootGrid.RequestedTheme = theme;
        ThemeResourceLookup.ApplyTitleBarCaptionColors(_appWindow, RootGrid.ActualTheme);
    }

    public void UpdateHotkeyHint(string? activeHotkeyDisplay)
    {
        _diagnostics.RunOnUi(() =>
        {
            string tip = string.IsNullOrWhiteSpace(activeHotkeyDisplay)
                ? "速记 (Ctrl+K)"
                : $"速记 (Ctrl+K / {activeHotkeyDisplay})";
            ToolTipService.SetToolTip(TitleBarQuickAddButton, tip);
        });
    }

    public void UpdateSettingsHealthDot()
    {
        if (_forceClosing || !App.IsHostAvailable)
        {
            return;
        }

        _diagnostics.RunOnUi(() =>
        {
            if (_forceClosing || !App.IsHostAvailable)
            {
                return;
            }

            bool hasIssue = !_diagnostics.ToastRegistered ||
                            !_diagnostics.ServerRunning ||
                            !_diagnostics.FirewallTcpRuleExists ||
                            !_diagnostics.FirewallUdpRuleExists;
            bool hasUpdate = _updateChecker?.AvailableUpdate is not null;
            SettingsHealthDot.Visibility = (hasIssue || hasUpdate) ? Visibility.Visible : Visibility.Collapsed;
            AutomationProperties.SetName(
                SettingsNavItem,
                hasIssue ? "设置（检测到待排查异常）" : (hasUpdate ? "设置（发现新版本）" : "设置"));
        });
    }

    private void OnDiagnosticsPropertyChanged(object? sender, PropertyChangedEventArgs e)
    {
        if (e.PropertyName is nameof(DiagnosticsState.ToastRegistered)
            or nameof(DiagnosticsState.ServerRunning)
            or nameof(DiagnosticsState.FirewallTcpRuleExists)
            or nameof(DiagnosticsState.FirewallUdpRuleExists))
        {
            UpdateSettingsHealthDot();
        }
    }

    // =========================================================================
    // I-18 / I-09a / N-30 / N-31: Global Overlay Banner & Undo Queue
    // =========================================================================

    public static void ShowGlobalBanner(
        string message,
        string? title = null,
        InfoBarSeverity severity = InfoBarSeverity.Informational,
        string? actionLabel = null,
        Func<Task>? actionCallback = null,
        int autoDismissMs = 4500,
        string? technicalDetails = null)
    {
        App.MainWindowInstance?.ShowBanner(message, title, severity, actionLabel, actionCallback, autoDismissMs, technicalDetails);
    }

    public static void ShowErrorBanner(string friendlyMessage, string? title = null, string? technicalDetails = null)
    {
        App.MainWindowInstance?.ShowBanner(
            friendlyMessage,
            title: title ?? "操作未能完成",
            severity: InfoBarSeverity.Error,
            autoDismissMs: 0,
            technicalDetails: technicalDetails);
    }

    public static void ShowUndoBanner(string message, Func<Task> undoAction, int ttlMs = 8000)
    {
        UndoService undo = App.Services.GetRequiredService<UndoService>();
        undo.Push(message, undoAction, ttlMs);
    }

    public static void ShowUndoBanner(string message, UndoToken? token, int ttlMs = 8000)
    {
        if (token is null)
        {
            ShowGlobalBanner(message, severity: InfoBarSeverity.Success);
            return;
        }

        TodoRepository repo = App.Services.GetRequiredService<TodoRepository>();
        ShowUndoBanner(message, () => repo.UndoAsync(token), ttlMs);
    }

    public void ShowBanner(
        string message,
        string? title = null,
        InfoBarSeverity severity = InfoBarSeverity.Informational,
        string? actionLabel = null,
        Func<Task>? actionCallback = null,
        int autoDismissMs = 4500,
        string? technicalDetails = null)
    {
        BannerSeverity mapped = severity switch
        {
            InfoBarSeverity.Success => BannerSeverity.Success,
            InfoBarSeverity.Warning => BannerSeverity.Warning,
            InfoBarSeverity.Error => BannerSeverity.Error,
            _ => BannerSeverity.Informational
        };

        int? overrideMs = mapped is BannerSeverity.Warning or BannerSeverity.Error
            ? 0
            : (autoDismissMs >= 0 ? autoDismissMs : (int?)null);

        _bannerQueue.Enqueue(new BannerMessage(
            Id: Guid.NewGuid(),
            Message: message,
            Title: title,
            Severity: mapped,
            ActionLabel: actionLabel,
            ActionCallback: actionCallback,
            IsUndo: false,
            TechnicalDetails: technicalDetails,
            OverrideAutoDismissMs: overrideMs));
    }

    private void OnUndoEntryChanged(object? sender, UndoEntry? entry)
    {
        if (entry is null)
        {
            return;
        }

        _bannerQueue.Enqueue(new BannerMessage(
            Id: entry.Id,
            Message: entry.Message,
            Title: null,
            Severity: BannerSeverity.Success,
            ActionLabel: "撤销 (Ctrl+Z)",
            ActionCallback: () => _undoService.TryUndoLatestAsync(),
            IsUndo: true,
            OverrideAutoDismissMs: entry.TtlMs));
    }

    private void OnUndoCompleted(object? sender, string originalMessage)
    {
        ShowBanner("已撤销上一项操作。", severity: InfoBarSeverity.Informational, autoDismissMs: 3000);
        _ = RefreshCurrentPageAsync();
    }

    private void OnUndoFailed(object? sender, Exception ex)
    {
        App.WriteCrashLog("UndoService", ex);
        UserFacingErrorInfo err = UserFacingError.From(ex, "撤销操作");
        ShowBanner(err.FriendlyMessage, title: "撤销失败", severity: InfoBarSeverity.Error, technicalDetails: err.TechnicalDetails);
    }

    private void OnActiveBannerChanged(object? sender, BannerMessage? banner)
    {
        _diagnostics.RunOnUi(() => RenderActiveBanner(banner));
    }

    private void RenderActiveBanner(BannerMessage? banner)
    {
        _bannerTickTimer.Stop();
        _activeBanner = banner;
        _bannerPaused = false;

        if (banner is null)
        {
            ShellInfoBar.IsOpen = false;
            ShellBannerOverlay.Visibility = Visibility.Collapsed;
            ShellBannerCountdownBar.Visibility = Visibility.Collapsed;
            return;
        }

        ShellInfoBar.Title = banner.Title ?? string.Empty;
        ShellInfoBar.Message = banner.Message;
        ShellInfoBar.Severity = banner.Severity switch
        {
            BannerSeverity.Success => InfoBarSeverity.Success,
            BannerSeverity.Warning => InfoBarSeverity.Warning,
            BannerSeverity.Error => InfoBarSeverity.Error,
            _ => InfoBarSeverity.Informational
        };

        if (!string.IsNullOrWhiteSpace(banner.ActionLabel) && banner.ActionCallback is not null)
        {
            ShellInfoBarActionButton.Content = banner.ActionLabel;
            ShellInfoBarActionButton.Visibility = Visibility.Visible;
            AutomationProperties.SetName(ShellInfoBarActionButton, banner.ActionLabel);
        }
        else
        {
            ShellInfoBarActionButton.Visibility = Visibility.Collapsed;
        }

        ShellInfoBarCopyDetailsButton.Content = "复制详情";
        ShellInfoBarCopyDetailsButton.Visibility = !string.IsNullOrWhiteSpace(banner.TechnicalDetails)
            ? Visibility.Visible
            : Visibility.Collapsed;

        ShellBannerOverlay.Visibility = Visibility.Visible;
        ShellInfoBar.IsOpen = true;
        MotionHelper.AnimateFadeSlideIn(ShellBannerOverlay, offsetY: -10, durationMs: 200);

        int effectiveMs = banner.EffectiveAutoDismissMs;
        if (effectiveMs > 0)
        {
            _bannerTotalMs = effectiveMs;
            _bannerRemainingMs = effectiveMs;
            ShellBannerCountdownBar.Value = 100;
            ShellBannerCountdownBar.Visibility = banner.IsUndo ? Visibility.Visible : Visibility.Collapsed;
            _bannerTickTimer.Start();
        }
        else
        {
            _bannerTotalMs = 0;
            _bannerRemainingMs = 0;
            ShellBannerCountdownBar.Visibility = Visibility.Collapsed;
        }
    }

    private void OnBannerTick(object? sender, object e)
    {
        if (_bannerPaused || _activeBanner is null || _bannerTotalMs <= 0)
        {
            return;
        }

        _bannerRemainingMs -= 50;
        if (_bannerRemainingMs <= 0)
        {
            _bannerTickTimer.Stop();
            Guid id = _activeBanner.Id;
            if (_activeBanner.IsUndo)
            {
                _undoService.Clear(id);
            }

            _bannerQueue.DismissCurrent(id);
            return;
        }

        if (ShellBannerCountdownBar.Visibility == Visibility.Visible)
        {
            ShellBannerCountdownBar.Value = Math.Clamp(_bannerRemainingMs * 100.0 / _bannerTotalMs, 0, 100);
        }
    }

    private void ShellBannerOverlay_PointerEntered(object sender, PointerRoutedEventArgs e) => _bannerPaused = true;
    private void ShellBannerOverlay_PointerExited(object sender, PointerRoutedEventArgs e) => _bannerPaused = false;
    private void ShellBannerOverlay_GotFocus(object sender, RoutedEventArgs e) => _bannerPaused = true;
    private void ShellBannerOverlay_LostFocus(object sender, RoutedEventArgs e) => _bannerPaused = false;

    private void ShellInfoBar_Closed(InfoBar sender, InfoBarClosedEventArgs args)
    {
        _bannerTickTimer.Stop();
        if (_activeBanner is BannerMessage current)
        {
            if (current.IsUndo)
            {
                _undoService.Clear(current.Id);
            }

            _bannerQueue.DismissCurrent(current.Id);
        }
    }

    private void ShellInfoBarActionButton_Click(object sender, RoutedEventArgs e)
    {
        BannerMessage? current = _activeBanner;
        if (current?.ActionCallback is null)
        {
            return;
        }

        Func<Task> callback = current.ActionCallback;
        _bannerTickTimer.Stop();
        _bannerQueue.DismissCurrent(current.Id);
        UiSafe.Run(callback, current.IsUndo ? "撤销操作" : "执行操作");
    }

    private void ShellInfoBarCopyDetails_Click(object sender, RoutedEventArgs e)
    {
        if (!string.IsNullOrWhiteSpace(_activeBanner?.TechnicalDetails))
        {
            ClipboardHelper.TrySetText(_activeBanner.TechnicalDetails);
            ShellInfoBarCopyDetailsButton.Content = "已复制";
        }
    }

    // =========================================================================
    // Window Lifecycle, Persistence (I-13) & Hide Side Effects (I-25)
    // =========================================================================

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
            _hasActivated = true;
            Activate();
            _appWindow.Show(activateWindow: true);
            if (_settings.WindowMaximized && _appWindow.Presenter is OverlappedPresenter maxPres)
            {
                maxPres.Maximize();
            }

            UpdateTitleBarInsets();
            ThemeResourceLookup.ApplyTitleBarCaptionColors(_appWindow, RootGrid.ActualTheme);
            // U-16: Move initial focus off the title bar quick-add button without drawing a keyboard focus ring.
            DispatcherQueue.TryEnqueue(() =>
            {
                if (ContentFrame.Content is IInitialFocusTarget target)
                {
                    target.FocusPrimaryControl();
                }
            });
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

    private void PersistWindowState()
    {
        if (Program.IsIsolatedDataDir)
        {
            return;
        }

        try
        {
            bool isMax = _appWindow.Presenter is OverlappedPresenter p && p.State == OverlappedPresenterState.Maximized;
            _settings.WindowMaximized = isMax;
            _settings.LastPageTag = _currentPageTag;

            if (!isMax && !IsIconic(_hwnd))
            {
                PointInt32 pos = _appWindow.Position;
                SizeInt32 size = _appWindow.Size;
                if (size.Width >= 400 && size.Height >= 300)
                {
                    _settings.WindowX = pos.X;
                    _settings.WindowY = pos.Y;
                    _settings.WindowWidth = size.Width;
                    _settings.WindowHeight = size.Height;
                }
            }

            _settingsStore.Save(_settings);
        }
        catch
        {
            // Non-fatal window state save failure.
        }
    }

    private void RestoreWindowBoundsOrDefault()
    {
        if (!Program.IsIsolatedDataDir &&
            _settings.WindowWidth is int savedW && savedW >= 600 &&
            _settings.WindowHeight is int savedH && savedH >= 480 &&
            _settings.WindowX is int savedX &&
            _settings.WindowY is int savedY)
        {
            try
            {
                var savedRect = new RectInt32(savedX, savedY, savedW, savedH);
                DisplayArea display = DisplayArea.GetFromRect(savedRect, DisplayAreaFallback.None);
                if (display is not null && display.WorkArea.Width > 0 && display.WorkArea.Height > 0)
                {
                    RectInt32 work = display.WorkArea;
                    double scale = GetDpiScale();
                    int minW = (int)Math.Round(MinLogicalWidth * scale);
                    int minH = (int)Math.Round(MinLogicalHeight * scale);
                    int w = Math.Clamp(savedW, minW, work.Width);
                    int h = Math.Clamp(savedH, minH, work.Height);
                    int x = Math.Clamp(savedX, work.X, Math.Max(work.X, work.X + work.Width - w));
                    int y = Math.Clamp(savedY, work.Y, Math.Max(work.Y, work.Y + work.Height - h));
                    _appWindow.MoveAndResize(new RectInt32(x, y, w, h));
                    return;
                }
            }
            catch
            {
                // Fallback to primary screen center when saved display is disconnected (I-13).
            }
        }

        ResizeForDpi(DefaultLogicalWidth, DefaultLogicalHeight);
    }

    private void TrimMemoryWhileHidden()
    {
        try
        {
            int previousCacheSize = ContentFrame.CacheSize;
            ContentFrame.CacheSize = 0;
            ContentFrame.Content = null;
            ContentFrame.BackStack.Clear();
            ContentFrame.CacheSize = previousCacheSize;
            _pageUnloadedForTray = true;
            GC.Collect(2, GCCollectionMode.Aggressive, blocking: true, compacting: true);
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
            presenter.PreferredMinimumWidth = (int)Math.Round(MinLogicalWidth * scale);
            presenter.PreferredMinimumHeight = (int)Math.Round(MinLogicalHeight * scale);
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
                int minW = (int)Math.Round(MinLogicalWidth * scale);
                int minH = (int)Math.Round(MinLogicalHeight * scale);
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
            // Fall through.
        }

        _appWindow.Resize(new SizeInt32(Math.Max(MinLogicalWidth, targetW), Math.Max(MinLogicalHeight, targetH)));
    }

    // =========================================================================
    // Navigation & Badges (I-01 / U-16)
    // =========================================================================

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
            int overdueTimerCount = data.Overdue.Count(x => x.Task.TriggerType == TriggerType.Timer);
            int activeTimerCount = data.ActiveTimers.Count + overdueTimerCount;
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
            trayIcon.UpdateTodayTasksMenu(data.Overdue.Concat(data.TodayActive).ToList());

            TaskbarIntegrationService taskbar = App.Services.GetRequiredService<TaskbarIntegrationService>();
            taskbar.UpdateOverlayBadge(trayAttentionCount, activeTimerCount);
        }
        catch
        {
            // Non-fatal badge update failure.
        }
    }

    private void OnContentFrameNavigationFailed(object sender, NavigationFailedEventArgs e)
    {
        App.WriteCrashLog("navigation-error", e.Exception);
        UserFacingErrorInfo err = UserFacingError.From(e.Exception, "加载页面");
        ShowBanner(err.FriendlyMessage, title: "页面加载失败", severity: InfoBarSeverity.Error, autoDismissMs: 0, technicalDetails: err.TechnicalDetails);
        e.Handled = true;
    }

    private void OnContentFrameNavigated(object sender, NavigationEventArgs e)
    {
        // U-16: Avoid programmatic focus box artifacts while ensuring keyboard focus leaves title bar buttons.
        if (ContentFrame.Content is IInitialFocusTarget focusTarget)
        {
            DispatcherQueue.TryEnqueue(() => focusTarget.FocusPrimaryControl());
        }
    }

    public void ForceClose()
    {
        PersistWindowState();
        _forceClosing = true;
        Close();
    }

    public void NavigateToTag(string tag, object? parameter = null)
    {
        // I-01: Map legacy "diagnostics" tag into Settings › 高级与诊断, and "all" into "plan".
        if (string.Equals(tag, "diagnostics", StringComparison.OrdinalIgnoreCase))
        {
            NavigateToTag("settings", parameter: "advanced");
            return;
        }

        string normalized = NormalizePageTag(tag);
        SelectNavItemByTag(normalized);
        NavigateTo(normalized, useTransition: true, parameter: parameter);
    }

    public void NavigateToPlanSegment(PlanSegment segment)
    {
        PlanFilterState filter = App.Services.GetRequiredService<PlanFilterState>();
        filter.ActiveSegment = segment;
        NavigateToTag("plan", parameter: "apply_filter");
    }

    public void NavigateToPlanWithFilter(TriggerType? triggerType = null, string? tagId = null, string? searchQuery = null)
    {
        PlanFilterState filter = App.Services.GetRequiredService<PlanFilterState>();
        filter.ActiveSegment = PlanSegment.All;
        if (triggerType.HasValue)
        {
            filter.SelectedTriggerType = triggerType;
        }

        if (tagId is not null)
        {
            filter.SelectedTagId = tagId;
        }

        if (searchQuery is not null)
        {
            filter.SearchQuery = searchQuery;
        }

        NavigateToTag("plan", parameter: "apply_filter");
    }

    private static string NormalizePageTag(string? tag) => (tag?.Trim().ToLowerInvariant()) switch
    {
        "plan" or "all" => "plan",
        "timer" => "timer",
        "ai" => "ai",
        "settings" => "settings",
        _ => "today"
    };

    private void SelectNavItemByTag(string normalizedTag)
    {
        NavigationViewItem? targetItem = NavView.MenuItems
            .Concat(NavView.FooterMenuItems)
            .OfType<NavigationViewItem>()
            .FirstOrDefault(i => string.Equals(i.Tag as string, normalizedTag, StringComparison.OrdinalIgnoreCase));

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
    }

    private void NavView_SelectionChanged(NavigationView sender, NavigationViewSelectionChangedEventArgs args)
    {
        if (_suppressNavSelection)
        {
            return;
        }

        if (args.SelectedItem is NavigationViewItem item && item.Tag is string tag)
        {
            NavigateTo(NormalizePageTag(tag), useTransition: true);
        }
    }

    private void NavigateTo(string tag, bool useTransition, object? parameter = null)
    {
        _currentPageTag = tag;
        Type pageType = tag switch
        {
            "today" => typeof(TodayPage),
            "plan" => typeof(AllTasksPage),
            "timer" => typeof(TimerPage),
            "ai" => typeof(AiAssistantPage),
            "settings" => typeof(SettingsPage),
            _ => typeof(TodayPage)
        };

        if (ContentFrame.CurrentSourcePageType != pageType || ContentFrame.Content is null)
        {
            NavigationTransitionInfo transition = useTransition && MotionHelper.AnimationsEnabled
                ? new EntranceNavigationTransitionInfo()
                : new SuppressNavigationTransitionInfo();
            ContentFrame.Navigate(pageType, parameter, transition);
        }
        else if (parameter is not null)
        {
            if (ContentFrame.Content is SettingsPage sp && parameter is string section)
            {
                sp.SelectSection(section);
            }
            else if (ContentFrame.Content is AllTasksPage ap)
            {
                ap.ApplyFilterStateFromSingleton();
            }
        }
    }

    // =========================================================================
    // Global Shortcuts & Title Bar Actions (I-01 / I-02 / I-11)
    // =========================================================================

    private void RootGrid_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        // Ctrl+, opens Settings (WinUI KeyboardAccelerator cannot express OEM comma cleanly in XAML).
        if ((int)e.Key == 188) // VK_OEM_COMMA
        {
            CoreVirtualKeyStates ctrl = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Control);
            if ((ctrl & CoreVirtualKeyStates.Down) == CoreVirtualKeyStates.Down)
            {
                e.Handled = true;
                NavigateToTag("settings");
            }
        }
    }

    private void TitleBarQuickAdd_Click(object sender, RoutedEventArgs e) => App.ShowQuickAddGlobal();

    private void TitleBarNewTask_Click(object sender, RoutedEventArgs e) =>
        UiSafe.Run(() => OpenNewTaskDialogAsync(), "新建待办");

    private void ShortcutNav_Invoked(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        switch (sender.Key)
        {
            case VirtualKey.Number1:
                NavigateToTag("today");
                args.Handled = true;
                break;
            case VirtualKey.Number2:
                NavigateToTag("plan");
                args.Handled = true;
                break;
            case VirtualKey.Number3:
                NavigateToTag("timer");
                args.Handled = true;
                break;
            case VirtualKey.Number4:
                NavigateToTag("ai");
                args.Handled = true;
                break;
            case VirtualKey.Number5:
                NavigateToTag("settings", parameter: "advanced");
                args.Handled = true;
                break;
            case VirtualKey.Number6:
                NavigateToTag("settings");
                args.Handled = true;
                break;
        }
    }

    private void ShortcutDiagnostics_Invoked(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        args.Handled = true;
        NavigateToTag("settings", parameter: "advanced");
    }

    private void ShortcutNewTask_Invoked(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        args.Handled = true;
        UiSafe.Run(() => OpenNewTaskDialogAsync(), "新建待办");
    }

    private void ShortcutQuickAdd_Invoked(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        args.Handled = true;
        App.ShowQuickAddGlobal();
    }

    private void ShortcutUndo_Invoked(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        // Preserve native text undo when editing inside TextBox / PasswordBox / RichEditBox.
        if (RootGrid.XamlRoot is not null)
        {
            object? focused = FocusManager.GetFocusedElement(RootGrid.XamlRoot);
            if (focused is TextBox or PasswordBox or RichEditBox or NumberBox or AutoSuggestBox)
            {
                return;
            }
        }

        if (_undoService.CanUndo)
        {
            args.Handled = true;
            UiSafe.Run(() => _undoService.TryUndoLatestAsync(), "撤销操作");
        }
    }

    // =========================================================================
    // F-08: TitleBar Global Search (Top 8 grouped suggestions -> Enter jumps to Plan All)
    // =========================================================================

    private sealed record GlobalSearchSuggestionItem(
        string TaskId,
        string? OccurrenceId,
        string DisplayText)
    {
        public override string ToString() => DisplayText;
    }

    private long _globalSearchSeq;

    private void GlobalSearchBox_TextChanged(AutoSuggestBox sender, AutoSuggestBoxTextChangedEventArgs args)
    {
        if (args.Reason != AutoSuggestionBoxTextChangeReason.UserInput)
        {
            return;
        }

        string query = sender.Text?.Trim() ?? string.Empty;
        long seq = Interlocked.Increment(ref _globalSearchSeq);
        if (string.IsNullOrEmpty(query))
        {
            sender.ItemsSource = null;
            return;
        }

        UiSafe.Run(async () =>
        {
            await Task.Delay(180);
            if (seq != Volatile.Read(ref _globalSearchSeq)) return;

            IReadOnlyList<GlobalSearchHit> hits = await _repository.GlobalSearchAsync(query, maxResults: 8);
            if (seq != Volatile.Read(ref _globalSearchSeq)) return;

            List<GlobalSearchSuggestionItem> list = hits.Select(h =>
            {
                string catLabel = h.Category switch
                {
                    GlobalSearchCategory.Today => "今天",
                    GlobalSearchCategory.Upcoming => "即将到来",
                    GlobalSearchCategory.Archived => "已归档",
                    _ => "其他"
                };
                string suffix = string.IsNullOrWhiteSpace(h.MatchedSnippet)
                    ? string.Empty
                    : $" · {ToastTextHelper.TruncatePreview(h.MatchedSnippet, 22)}";
                return new GlobalSearchSuggestionItem(
                    h.TaskWithTags.Task.Id,
                    h.TaskWithTags.NextActiveOccurrence?.Id,
                    $"[{catLabel}] {h.TaskWithTags.Task.Title}{suffix}");
            }).ToList();

            sender.ItemsSource = list;
        }, "全局搜索");
    }

    private void GlobalSearchBox_SuggestionChosen(AutoSuggestBox sender, AutoSuggestBoxSuggestionChosenEventArgs args)
    {
        // Do not open detail here: WinUI AutoSuggestBox raises SuggestionChosen during keyboard arrowing
        // and always fires QuerySubmitted with ChosenSuggestion once the user confirms a choice.
        if (args.SelectedItem is GlobalSearchSuggestionItem item)
        {
            sender.Text = item.DisplayText;
        }
    }

    private void GlobalSearchBox_QuerySubmitted(AutoSuggestBox sender, AutoSuggestBoxQuerySubmittedEventArgs args)
    {
        if (args.ChosenSuggestion is GlobalSearchSuggestionItem chosen)
        {
            sender.Text = string.Empty;
            sender.ItemsSource = null;
            NavigateToPlanSegment(PlanSegment.All);
            DispatcherQueue.TryEnqueue(() =>
            {
                if (ContentFrame.Content is AllTasksPage ap)
                {
                    UiSafe.Run(() => ap.OpenDetailAsync(chosen.TaskId, chosen.OccurrenceId), "查看搜索结果详情");
                }
            });
            return;
        }

        string query = args.QueryText?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(query)) return;

        sender.ItemsSource = null;
        PlanFilterState filter = App.Services.GetRequiredService<PlanFilterState>();
        filter.Clear();
        filter.ActiveSegment = PlanSegment.All;
        filter.SearchQuery = query;
        NavigateToTag("plan", parameter: "apply_filter");
    }

    private void ShortcutSearch_Invoked(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        args.Handled = true;
        if (ContentFrame.Content is SettingsPage sp)
        {
            sp.FocusSearchBox();
            return;
        }

        GlobalSearchBox.Focus(FocusState.Programmatic);
    }

    private void ShortcutRefresh_Invoked(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        args.Handled = true;
        UiSafe.Run(RefreshCurrentPageAsync, "刷新页面");
    }

    private void ShortcutHelp_Invoked(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        args.Handled = true;
        UiSafe.Run(ShowKeyboardHelpDialogAsync, "快捷键帮助");
    }

    private async Task ShowKeyboardHelpDialogAsync()
    {
        GlobalHotkeyService hotkey = App.Services.GetRequiredService<GlobalHotkeyService>();
        string globalHotkeyStr = hotkey.ActiveHintOrNull ?? "未启用";

        var rows = new (string Section, (string Keys, string Desc)[] Items)[]
        {
            ("全局导航与动作", [
                ("Ctrl + N", "新建待办"),
                ("Ctrl + K", "打开速记浮窗"),
                (globalHotkeyStr, "系统全局呼出速记"),
                ("Ctrl + F", "聚焦搜索"),
                ("Ctrl + Z", "撤销最近一项操作"),
                ("Ctrl + 1 / 2 / 3 / 4", "切换 今天 / 计划 / 计时 / 助手"),
                ("Ctrl + ,", "打开设置"),
                ("Ctrl + Shift + D", "打开设置 › 高级与诊断"),
                ("F5 / F1", "刷新页面 / 查看快捷键帮助")
            ]),
            ("今天页与列表操作", [
                ("↑ / ↓", "移动选中行并联动右侧详情"),
                ("Space", "完成当前选中任务"),
                ("Enter", "打开右侧详情 / 窄窗详情"),
                ("Ctrl + Enter", "编辑任务完整规则"),
                ("S / T / R", "推迟 10 分钟 / 推迟到今晚 / 改到任意时间"),
                ("Ctrl + A", "计划「全部」页全选进入批量操作"),
                ("Delete", "删除任务（可 Ctrl+Z 撤销）"),
                ("Alt + ← / →", "今天页切换前/后一天"),
                ("Home / Esc", "回到今天 / 关闭详情面板")
            ]),
            ("速记与编辑器", [
                ("Enter / Shift + Enter", "速记连续添加 / 添加并关闭"),
                ("Ctrl + Enter", "速记智能解析 / 编辑器保存并关闭"),
                ("Ctrl + S", "编辑器保存")
            ])
        };

        var panel = new StackPanel { Spacing = 14 };
        foreach (var (section, items) in rows)
        {
            var group = new StackPanel { Spacing = 6 };
            group.Children.Add(new TextBlock
            {
                Text = section,
                Style = Application.Current.Resources["SectionTitleTextStyle"] as Style
            });

            foreach (var (keys, desc) in items)
            {
                var row = new Grid { ColumnSpacing = 12 };
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(168) });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

                var keyBorder = new Border
                {
                    Background = ThemeResourceLookup.GetBrush(RootGrid, "InputFillBrush"),
                    CornerRadius = new CornerRadius(6),
                    Padding = new Thickness(8, 3, 8, 3),
                    HorizontalAlignment = HorizontalAlignment.Left,
                    Child = new TextBlock
                    {
                        Text = keys,
                        Style = Application.Current.Resources["MonoTextStyle"] as Style,
                        Foreground = ThemeResourceLookup.GetBrush(RootGrid, "TextPrimaryBrush")
                    }
                };
                Grid.SetColumn(keyBorder, 0);

                var descBlock = new TextBlock
                {
                    Text = desc,
                    Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                    VerticalAlignment = VerticalAlignment.Center
                };
                Grid.SetColumn(descBlock, 1);

                row.Children.Add(keyBorder);
                row.Children.Add(descBlock);
                group.Children.Add(row);
            }

            panel.Children.Add(group);
        }

        var dialog = new ContentDialog
        {
            Title = "键盘快捷键",
            Content = new ScrollViewer { MaxHeight = 480, Content = panel },
            CloseButtonText = "知道了",
            DefaultButton = ContentDialogButton.Close
        };

        await _dialogService.ShowAsync(dialog, RootGrid);
    }

    public async Task ShowOnboardingDialogAsync()
    {
        if (RootGrid.XamlRoot is null)
        {
            return;
        }

        var dialog = new OnboardingDialog(
            _repository,
            _settings,
            _settingsStore,
            App.Services.GetRequiredService<NotificationService>(),
            App.Services.GetRequiredService<AutostartService>(),
            App.Services.GetRequiredService<FirewallService>(),
            App.Services.GetRequiredService<PairingSessionManager>(),
            App.Services.GetRequiredService<LanSyncServerService>(),
            App.Services.GetRequiredService<AiAssistantService>(),
            _diagnostics);

        await _dialogService.ShowAsync(dialog, RootGrid);
        if (dialog.CreatedStarterTemplates)
        {
            await RefreshCurrentPageAsync();
        }
    }

    public async Task OpenNewTaskDialogAsync(
        TriggerType? initialTriggerType = null,
        string? initialTitle = null,
        string? initialNotes = null,
        long? initialDueAtMs = null,
        AckMode? initialAckMode = null,
        TodoAssistant.Core.Ai.InlineQuickAddPreview? initialNlPreview = null)
    {
        if (RootGrid.XamlRoot is null)
        {
            return;
        }

        var dialog = new TaskEditorDialog(
            _repository,
            _settings,
            existingTask: null,
            initialTriggerType: initialTriggerType,
            initialTitle: initialTitle,
            initialNotes: initialNotes,
            initialDueAtMs: initialDueAtMs,
            initialAckMode: initialAckMode,
            initialNlPreview: initialNlPreview);
        ContentDialogResult? result = await _dialogService.ShowAsync(dialog, RootGrid);
        if (result is null)
        {
            return;
        }

        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            await RefreshCurrentPageAsync();
            if (dialog.WasSaved && !string.IsNullOrWhiteSpace(dialog.SavedTaskTitle))
            {
                ShowBanner(
                    ActionCopyCatalog.FormatSaved(dialog.SavedTaskTitle, dialog.SavedTriggerType, isEdit: false),
                    severity: InfoBarSeverity.Success);
            }
        }
    }

    public async Task RefreshCurrentPageAsync()
    {
        if (ContentFrame.Content is IRefreshablePage refreshable)
        {
            await refreshable.RefreshAsync();
        }

        await RefreshNavBadgesAsync();
    }

    private void OnAppWindowClosing(AppWindow sender, AppWindowClosingEventArgs args)
    {
        PersistWindowState();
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
        _diagnostics.PropertyChanged -= OnDiagnosticsPropertyChanged;
        _bannerQueue.ActiveBannerChanged -= OnActiveBannerChanged;
        _undoService.EntryChanged -= OnUndoEntryChanged;
        _undoService.UndoCompleted -= OnUndoCompleted;
        _undoService.UndoFailed -= OnUndoFailed;
        _appWindow.Changed -= OnAppWindowChanged;
        _bannerTickTimer.Stop();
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

public interface IInitialFocusTarget
{
    void FocusPrimaryControl();
}
