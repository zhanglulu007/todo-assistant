using System.Runtime.InteropServices;
using Microsoft.UI;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media.Imaging;
using TodoAssistant.App.Services;
using Windows.Graphics;
using WinRT.Interop;

namespace TodoAssistant.App.Views;

public sealed partial class MainWindow : Window
{
    private readonly IntPtr _hwnd;
    private readonly AppWindow _appWindow;
    private readonly PowerMonitorService _powerMonitor;
    private bool _forceClosing;

    public IntPtr WindowHandle => _hwnd;

    /// <summary>
    /// Returns true if the application is genuinely exiting; false means hide to tray.
    /// </summary>
    public event Func<bool>? ClosingToTrayRequested;

    public MainWindow(DiagnosticsState diagnostics, PowerMonitorService powerMonitor)
    {
        _powerMonitor = powerMonitor;
        InitializeComponent();

        _hwnd = WindowNative.GetWindowHandle(this);
        WindowId windowId = Win32Interop.GetWindowIdFromWindow(_hwnd);
        _appWindow = AppWindow.GetFromWindowId(windowId);

        Title = "待办助手";
        ExtendsContentIntoTitleBar = true;
        SetTitleBar(AppTitleBar);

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

        ResizeForDpi(1120, 760);
        _appWindow.Closing += OnAppWindowClosing;

        _powerMonitor.Attach(_hwnd);

        // Navigate to Today page by default.
        NavView.SelectedItem = NavView.MenuItems[0];
        NavigateTo("today");

        _ = diagnostics; // Kept for future shell status indicators in M1+.
    }

    public void ShowAndActivate()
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

        // Briefly toggle topmost to reliably surface above other windows when woken from tray or single-instance redirect.
        SetWindowPos(_hwnd, HwndTopmost, 0, 0, 0, 0, SwpNoMove | SwpNoSize | SwpShowWindow);
        SetWindowPos(_hwnd, HwndNoTopmost, 0, 0, 0, 0, SwpNoMove | SwpNoSize | SwpShowWindow);
        SetForegroundWindow(_hwnd);
    }

    private void ResizeForDpi(int logicalWidth, int logicalHeight)
    {
        uint dpi = GetDpiForWindow(_hwnd);
        double scale = dpi > 0 ? dpi / 96.0 : 1.0;
        int targetW = (int)Math.Round(logicalWidth * scale);
        int targetH = (int)Math.Round(logicalHeight * scale);

        try
        {
            DisplayArea display = DisplayArea.GetFromWindowId(_appWindow.Id, DisplayAreaFallback.Primary);
            RectInt32 work = display.WorkArea;
            targetW = Math.Min(targetW, Math.Max(800, work.Width - 60));
            targetH = Math.Min(targetH, Math.Max(600, work.Height - 60));
            _appWindow.Resize(new SizeInt32(targetW, targetH));
            int x = work.X + Math.Max(0, (work.Width - targetW) / 2);
            int y = work.Y + Math.Max(0, (work.Height - targetH) / 2);
            _appWindow.Move(new PointInt32(x, y));
        }
        catch
        {
            _appWindow.Resize(new SizeInt32(targetW, targetH));
        }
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
        object? targetItem = NavView.MenuItems
            .Concat(NavView.FooterMenuItems)
            .OfType<NavigationViewItem>()
            .FirstOrDefault(i => string.Equals(i.Tag as string, tag, StringComparison.OrdinalIgnoreCase));

        if (targetItem is not null)
        {
            NavView.SelectedItem = targetItem;
        }

        NavigateTo(tag);
    }

    private void NavView_SelectionChanged(NavigationView sender, NavigationViewSelectionChangedEventArgs args)
    {
        if (args.SelectedItem is NavigationViewItem item && item.Tag is string tag)
        {
            NavigateTo(tag);
        }
    }

    private void NavigateTo(string tag)
    {
        Type? pageType = tag switch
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
            ContentFrame.Navigate(pageType);
        }
    }

    private void OnAppWindowClosing(AppWindow sender, AppWindowClosingEventArgs args)
    {
        bool shouldExit = _forceClosing || (ClosingToTrayRequested?.Invoke() ?? false);
        if (!shouldExit)
        {
            args.Cancel = true;
            _appWindow.Hide();
        }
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
}
