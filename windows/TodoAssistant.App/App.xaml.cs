using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.Windows.AppLifecycle;
using Microsoft.Windows.AppNotifications;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.App.Views;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Scheduling;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.App;

public partial class App : Application
{
    private static App? s_current;

    private IHost? _host;
    private MainWindow? _mainWindow;
    private bool _isExiting;

    public static IServiceProvider Services =>
        s_current?._host?.Services
        ?? throw new InvalidOperationException("Application host has not been initialized.");

    public static MainWindow? MainWindowInstance => s_current?._mainWindow;

    public App()
    {
        s_current = this;
        InitializeComponent();
        UnhandledException += OnUnhandledException;
    }

    protected override async void OnLaunched(LaunchActivatedEventArgs args)
    {
        try
        {
            DispatcherQueue uiDispatcher = DispatcherQueue.GetForCurrentThread();

            _host = BuildHost();

            DiagnosticsState diagnostics = Services.GetRequiredService<DiagnosticsState>();
            diagnostics.AttachDispatcher(uiDispatcher);

            SettingsStore settingsStore = Services.GetRequiredService<SettingsStore>();
            AppSettings settings = Services.GetRequiredService<AppSettings>();
            AppDatabase database = Services.GetRequiredService<AppDatabase>();
            IReminderScheduler scheduler = Services.GetRequiredService<IReminderScheduler>();
            NotificationService notificationService = Services.GetRequiredService<NotificationService>();
            FirewallService firewallService = Services.GetRequiredService<FirewallService>();
            TrayIconService trayIcon = Services.GetRequiredService<TrayIconService>();
            PowerMonitorService powerMonitor = Services.GetRequiredService<PowerMonitorService>();

            diagnostics.DeviceId = settings.DeviceId;
            diagnostics.DeviceName = settings.DeviceName;
            diagnostics.SettingsPath = settingsStore.SettingsFilePath;
            diagnostics.DatabasePath = database.DatabasePath;

            // Initialize SQLite (WAL mode + spike_event_log table) and load recent log history.
            await database.InitializeAsync();
            diagnostics.DatabaseJournalMode = (await database.GetJournalModeAsync()).ToUpperInvariant();
            IReadOnlyList<SpikeEventRecord> recentEvents = await database.GetRecentSpikeEventsAsync(200);
            diagnostics.SetSpikeEvents(recentEvents);

            // Start in-app reminder scheduler.
            scheduler.Start();

            // Register native Toast notifications (must subscribe NotificationInvoked before Register).
            notificationService.SetShowMainWindowCallback(ShowMainWindow);
            notificationService.Initialize();

            // Refresh firewall status and LAN IPs.
            FirewallStatusSnapshot fw = firewallService.CheckStatus();
            diagnostics.FirewallTcpRuleExists = fw.TcpRuleExists;
            diagnostics.FirewallUdpRuleExists = fw.UdpRuleExists;
            diagnostics.FirewallStatusText = fw.SummaryText;
            diagnostics.NetworkProfileWarning = fw.ProfileWarningText;
            diagnostics.RefreshLanAddresses();

            // Create main window (kept hidden if --background or cold background toast action).
            _mainWindow = new MainWindow(diagnostics, powerMonitor);
            _mainWindow.ClosingToTrayRequested += () =>
            {
                if (_isExiting)
                {
                    return true;
                }

                // Ensure tray icon exists before hiding to tray; if still unavailable (e.g. headless session),
                // exit cleanly rather than stranding an unreachable hidden process.
                if (!trayIcon.EnsureCreated())
                {
                    _ = ExitApplicationAsync();
                    return true;
                }

                return false;
            };

            // Initialize system tray icon immediately so background mode always has tray access.
            trayIcon.Initialize(
                onOpenWindow: ShowMainWindow,
                onQuickAdd: () =>
                {
                    ShowMainWindow();
                    _mainWindow?.ShowQuickAddPlaceholder();
                },
                onExit: () => _ = ExitApplicationAsync());

            // Start Generic Host (starts embedded Kestrel LAN sync server + mDNS advertisement).
            await _host.StartAsync();

            // Handle initial cold activation (e.g., user clicked a Toast action while app was closed).
            bool showWindow = !Program.StartInBackground;
            AppActivationArguments? initialArgs = Program.InitialActivationArgs;
            if (initialArgs?.Kind == ExtendedActivationKind.AppNotification &&
                initialArgs.Data is AppNotificationActivatedEventArgs toastArgs)
            {
                bool toastWantsWindow = await notificationService.HandleToastActivationAsync(
                    toastArgs,
                    isColdStart: true);
                showWindow = toastWantsWindow;
            }

            if (showWindow)
            {
                ShowMainWindow();
            }
            else
            {
                await database.InsertSpikeEventAsync(
                    category: "lifecycle",
                    action: "started_background",
                    summary: "应用已在后台托盘模式启动");
            }
        }
        catch (Exception ex)
        {
            System.Diagnostics.Debug.WriteLine($"Fatal error during App.OnLaunched: {ex}");
            try
            {
                string crashLog = Path.Combine(AppPaths.DefaultDataDirectory, "startup-error.log");
                Directory.CreateDirectory(AppPaths.DefaultDataDirectory);
                File.AppendAllText(crashLog, $"[{DateTimeOffset.Now:O}] {ex}{Environment.NewLine}");
            }
            catch
            {
                // Ignore secondary logging failure.
            }

            Exit();
        }
    }

    public void ShowMainWindow()
    {
        if (_mainWindow is null)
        {
            return;
        }

        DiagnosticsState diagnostics = Services.GetRequiredService<DiagnosticsState>();
        diagnostics.RunOnUi(() => _mainWindow.ShowAndActivate());
    }

    public async Task ExitApplicationAsync()
    {
        if (_isExiting)
        {
            return;
        }

        _isExiting = true;

        try
        {
            if (_host is not null)
            {
                TrayIconService tray = Services.GetRequiredService<TrayIconService>();
                tray.Dispose();

                PowerMonitorService power = Services.GetRequiredService<PowerMonitorService>();
                power.Dispose();

                IReminderScheduler scheduler = Services.GetRequiredService<IReminderScheduler>();
                await scheduler.StopAsync();

                using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(5));
                await _host.StopAsync(cts.Token);
                _host.Dispose();
                _host = null;
            }
        }
        catch
        {
            // Best effort graceful shutdown.
        }
        finally
        {
            _mainWindow?.ForceClose();
            Exit();
        }
    }

    internal static void HandleRedirectedActivation(AppActivationArguments e)
    {
        App? app = s_current;
        if (app?._host is null)
        {
            return;
        }

        if (e.Kind == ExtendedActivationKind.AppNotification &&
            e.Data is AppNotificationActivatedEventArgs toastArgs)
        {
            NotificationService notifications = Services.GetRequiredService<NotificationService>();
            _ = Task.Run(async () =>
            {
                bool shouldShow = await notifications.HandleToastActivationAsync(toastArgs, isColdStart: false);
                if (shouldShow)
                {
                    app.ShowMainWindow();
                }
            });
            return;
        }

        app.ShowMainWindow();
    }

    private static IHost BuildHost()
    {
        HostApplicationBuilder builder = Host.CreateApplicationBuilder();
        builder.Logging.ClearProviders();
        builder.Logging.AddDebug();

        builder.Services.AddSingleton(_ => new SettingsStore());
        builder.Services.AddSingleton(sp => sp.GetRequiredService<SettingsStore>().LoadOrCreate());
        builder.Services.AddSingleton(_ => new AppDatabase());
        builder.Services.AddSingleton<IReminderScheduler>(_ => new InAppReminderScheduler());

        builder.Services.AddSingleton<DiagnosticsState>();
        builder.Services.AddSingleton<AutostartService>();
        builder.Services.AddSingleton<FirewallService>();
        builder.Services.AddSingleton<PowerMonitorService>();
        builder.Services.AddSingleton<NotificationService>();
        builder.Services.AddSingleton<MdnsAdvertiserService>();
        builder.Services.AddSingleton<TrayIconService>();

        builder.Services.AddSingleton<LanSyncServerService>();
        builder.Services.AddHostedService(sp => sp.GetRequiredService<LanSyncServerService>());

        builder.Services.AddTransient<DiagnosticsViewModel>();
        builder.Services.AddTransient<SettingsViewModel>();

        return builder.Build();
    }

    private void OnUnhandledException(object sender, Microsoft.UI.Xaml.UnhandledExceptionEventArgs e)
    {
        try
        {
            string crashLog = Path.Combine(AppPaths.DefaultDataDirectory, "unhandled-error.log");
            Directory.CreateDirectory(AppPaths.DefaultDataDirectory);
            File.AppendAllText(crashLog, $"[{DateTimeOffset.Now:O}] {e.Exception}{Environment.NewLine}");
        }
        catch
        {
            // Ignore secondary logging failure.
        }
    }
}
