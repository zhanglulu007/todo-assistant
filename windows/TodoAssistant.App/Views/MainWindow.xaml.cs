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

        _appWindow.Resize(new SizeInt32(1080, 740));
        _appWindow.Closing += OnAppWindowClosing;

        _powerMonitor.Attach(_hwnd);

        // Navigate to Today page by default.
        NavView.SelectedItem = NavView.MenuItems[0];
        NavigateTo("today");

        _ = diagnostics; // Kept for future shell status indicators in M1+.
    }

    public void ShowAndActivate()
    {
        if (_appWindow.Presenter is OverlappedPresenter presenter &&
            presenter.State == OverlappedPresenterState.Minimized)
        {
            presenter.Restore();
        }

        _appWindow.Show();
        Activate();
        SetForegroundWindow(_hwnd);
    }

    public void ShowQuickAddPlaceholder()
    {
        NavigateToTag("today");
        ShellInfoBar.Title = "快速添加（占位）";
        ShellInfoBar.Message = "全局热键与快速添加待办弹窗将在 M1 阶段实现。当前可在“诊断”页验证通知与局域网同步。";
        ShellInfoBar.IsOpen = true;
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

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetForegroundWindow(IntPtr hWnd);
}
