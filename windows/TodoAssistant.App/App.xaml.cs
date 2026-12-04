using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.Windows.AppLifecycle;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.App.Views;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Scheduling;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Sync;

namespace TodoAssistant.App;

public partial class App : Application
{
    private static App? s_current;

    private IHost? _host;
    private MainWindow? _mainWindow;
    private QuickAddWindow? _quickAddWindow;
    private EventHandler? _repoDataChangedHandler;
    private EventHandler<AppSettings>? _settingsSavedHandler;
    private bool _isExiting;

    public static IServiceProvider Services =>
        s_current?._host?.Services
        ?? throw new InvalidOperationException("Application host has not been initialized.");

    public static MainWindow? MainWindowInstance => s_current?._mainWindow;

    public static void ShowQuickAddGlobal() => s_current?.ShowQuickAddWindow();

    public static ElementTheme ParseElementTheme(string? themeMode) =>
        (themeMode?.Trim().ToLowerInvariant()) switch
        {
            "light" => ElementTheme.Light,
            "dark" => ElementTheme.Dark,
            _ => ElementTheme.Default
        };

    public static void ApplyThemeToWindows(string? themeMode) => s_current?.ApplyThemeInternal(themeMode);

    private void ApplyThemeInternal(string? themeMode)
    {
        ElementTheme theme = ParseElementTheme(themeMode);
        if (_host is null)
        {
            _mainWindow?.ApplyTheme(theme);
            _quickAddWindow?.ApplyTheme(theme);
            return;
        }

        DiagnosticsState diagnostics = Services.GetRequiredService<DiagnosticsState>();
        diagnostics.RunOnUi(() =>
        {
            _mainWindow?.ApplyTheme(theme);
            _quickAddWindow?.ApplyTheme(theme);
        });
    }

    public App()
    {
        s_current = this;
        InitializeComponent();
        UnhandledException += OnUnhandledException;
        AppDomain.CurrentDomain.UnhandledException += (_, args) =>
            LogCrash("appdomain-unhandled", args.ExceptionObject?.ToString() ?? "Unknown AppDomain exception");
        TaskScheduler.UnobservedTaskException += (_, args) =>
        {
            LogCrash("unobserved-task", args.Exception.ToString());
            args.SetObserved();
        };
    }

    protected override async void OnLaunched(LaunchActivatedEventArgs args)
    {
        try
        {
            ResetStartupTrace();
            WriteStartupTrace($"OnLaunched begin pid={Environment.ProcessId} bg={Program.StartInBackground} fromToast={Program.StartedFromToast} args=[{string.Join(" ", Program.CommandLineArgs)}]");

            DispatcherQueue uiDispatcher = DispatcherQueue.GetForCurrentThread();

            _host = BuildHost();

            DiagnosticsState diagnostics = Services.GetRequiredService<DiagnosticsState>();
            diagnostics.AttachDispatcher(uiDispatcher);

            SettingsStore settingsStore = Services.GetRequiredService<SettingsStore>();
            AppSettings settings = Services.GetRequiredService<AppSettings>();
            AppDatabase database = Services.GetRequiredService<AppDatabase>();
            TodoRepository repository = Services.GetRequiredService<TodoRepository>();
            IReminderScheduler scheduler = Services.GetRequiredService<IReminderScheduler>();
            NotificationService notificationService = Services.GetRequiredService<NotificationService>();
            ReminderOrchestratorService orchestrator = Services.GetRequiredService<ReminderOrchestratorService>();
            AutostartService autostartService = Services.GetRequiredService<AutostartService>();
            FirewallService firewallService = Services.GetRequiredService<FirewallService>();
            TrayIconService trayIcon = Services.GetRequiredService<TrayIconService>();
            PowerMonitorService powerMonitor = Services.GetRequiredService<PowerMonitorService>();
            GlobalHotkeyService hotkeyService = Services.GetRequiredService<GlobalHotkeyService>();

            if (autostartService.RefreshPathIfEnabled())
            {
                WriteStartupTrace($"Autostart path refreshed to {autostartService.GetCurrentCommand()}");
            }

            diagnostics.DeviceId = settings.DeviceId;
            diagnostics.DeviceName = settings.DeviceName;
            diagnostics.SettingsPath = settingsStore.SettingsFilePath;
            diagnostics.DatabasePath = database.DatabasePath;

            // Initialize SQLite (WAL mode + M0 spike_event_log + M1 domain tables) & seed HLC clock.
            await repository.InitializeAsync();
            diagnostics.DatabaseJournalMode = (await database.GetJournalModeAsync()).ToUpperInvariant();
            IReadOnlyList<SpikeEventRecord> recentEvents = await database.GetRecentSpikeEventsAsync(200);
            diagnostics.SetSpikeEvents(recentEvents);
            WriteStartupTrace($"DB initialized journal={diagnostics.DatabaseJournalMode}");

            // Start in-app reminder scheduler.
            scheduler.Start();

            // Register native WinRT Toast notifications + COM activator before showing UI.
            notificationService.SetShowMainWindowCallback(ShowMainWindow);
            notificationService.MarkColdStartFromToast(Program.StartedFromToast);
            notificationService.Initialize();

            // Create main window immediately and activate FIRST before H.NotifyIcon / async background work.
            _mainWindow = new MainWindow(diagnostics, powerMonitor);
            _mainWindow.ApplyTheme(ParseElementTheme(settings.ThemeMode));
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

            // Attach global Alt+Shift+Space hotkey on main HWND (distinct subclass ID from PowerMonitorService).
            hotkeyService.HotkeyPressed += (_, _) => ShowQuickAddWindow();
            hotkeyService.Attach(_mainWindow.WindowHandle, settings.QuickAddHotkeyEnabled);
            WriteStartupTrace($"MainWindow created: {_mainWindow.GetWindowDiagnosticSummary()}");

            // Show and activate main window IMMEDIATELY (before TaskbarIcon.ForceCreate) so WinUI XAML paints reliably.
            bool showWindow = !Program.StartInBackground && !Program.StartedFromToast;
            if (showWindow)
            {
                ShowMainWindow();
                WriteStartupTrace($"MainWindow shown: {_mainWindow.GetWindowDiagnosticSummary()}");
            }
            else
            {
                await database.InsertSpikeEventAsync(
                    category: "lifecycle",
                    action: Program.StartedFromToast ? "started_from_toast" : "started_background",
                    summary: Program.StartedFromToast ? "应用由 Toast 通知冷启动唤起" : "应用已在后台托盘模式启动");
            }

            // Initialize system tray icon AFTER MainWindow.Activate() so H.NotifyIcon never interferes with initial XAML island setup.
            trayIcon.Initialize(
                onOpenWindow: ShowMainWindow,
                onQuickAdd: ShowQuickAddWindow,
                onStartTimer: OnTrayStartTimer,
                onToggleQuietHours: OnTrayToggleQuietHours,
                onExit: () => _ = ExitApplicationAsync(),
                quietHoursEnabled: settings.QuietHoursEnabled);
            WriteStartupTrace($"TrayIcon initialized created={trayIcon.IsCreated} status={trayIcon.StatusText}");

            _repoDataChangedHandler = (_, _) => _ = RefreshTrayTimerTemplatesAsync();
            repository.DataChanged += _repoDataChangedHandler;

            _settingsSavedHandler = (_, updated) =>
            {
                trayIcon.UpdateQuietHoursState(updated.QuietHoursEnabled);
                ApplyThemeToWindows(updated.ThemeMode);
            };
            settingsStore.SettingsSaved += _settingsSavedHandler;

            _ = RefreshTrayTimerTemplatesAsync();

            // Refresh firewall status and LAN IPs without blocking initial window paint.
            _ = Task.Run(() =>
            {
                FirewallStatusSnapshot fw = firewallService.CheckStatus();
                diagnostics.RunOnUi(() =>
                {
                    diagnostics.FirewallTcpRuleExists = fw.TcpRuleExists;
                    diagnostics.FirewallUdpRuleExists = fw.UdpRuleExists;
                    diagnostics.FirewallStatusText = fw.SummaryText;
                    diagnostics.NetworkProfileWarning = fw.ProfileWarningText;
                });
                diagnostics.RefreshLanAddresses();
            });

            // Start M1 Reminder Orchestrator & embedded Kestrel + mDNS server asynchronously.
            await orchestrator.StartAsync();
            await _host.StartAsync();
            WriteStartupTrace($"Host started cleanly. Window={_mainWindow.GetWindowDiagnosticSummary()}");
        }
        catch (Exception ex)
        {
            System.Diagnostics.Debug.WriteLine($"Fatal error during App.OnLaunched: {ex}");
            LogCrash("startup-error", ex.ToString());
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

    public void ShowQuickAddWindow()
    {
        if (_host is null || _isExiting)
        {
            return;
        }

        DiagnosticsState diagnostics = Services.GetRequiredService<DiagnosticsState>();
        diagnostics.RunOnUi(() =>
        {
            if (_quickAddWindow is not null)
            {
                _quickAddWindow.FocusInputAndBringToFront();
                return;
            }

            TodoRepository repo = Services.GetRequiredService<TodoRepository>();
            AppSettings settings = Services.GetRequiredService<AppSettings>();
            AiAssistantService aiService = Services.GetRequiredService<AiAssistantService>();
            var win = new QuickAddWindow(repo, settings, aiService);
            win.ApplyTheme(ParseElementTheme(settings.ThemeMode));
            win.Closed += (_, _) => _quickAddWindow = null;
            _quickAddWindow = win;
            win.FocusInputAndBringToFront();
        });
    }

    private async Task RefreshTrayTimerTemplatesAsync()
    {
        if (_host is null || _isExiting)
        {
            return;
        }

        try
        {
            TodoRepository repository = Services.GetRequiredService<TodoRepository>();
            TrayIconService trayIcon = Services.GetRequiredService<TrayIconService>();
            IReadOnlyList<TaskWithTags> templates = await repository.GetTimerTemplatesAsync().ConfigureAwait(false);
            trayIcon.UpdateTimerTemplates(templates.Select(t => t.Task).ToList());
        }
        catch (Exception ex)
        {
            System.Diagnostics.Debug.WriteLine($"Failed to refresh tray timer templates: {ex}");
        }
    }

    private void OnTrayStartTimer(TaskItem template)
    {
        if (_host is null || _isExiting)
        {
            return;
        }

        _ = Task.Run(async () =>
        {
            try
            {
                TodoRepository repository = Services.GetRequiredService<TodoRepository>();
                NotificationService notifications = Services.GetRequiredService<NotificationService>();

                Occurrence occ = await repository.StartTimerAsync(template.Id).ConfigureAwait(false);
                int minutes = Math.Max(1, template.TimerMinutes ?? 1);
                long dueAtMs = occ.ScheduledAtMs ?? DateTimeOffset.UtcNow.AddMinutes(minutes).ToUnixTimeMilliseconds();
                await notifications.SendQuickTimerStartedToastAsync(template.Title, minutes, dueAtMs).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                System.Diagnostics.Debug.WriteLine($"Failed to start timer from tray: {ex}");
            }
        });
    }

    private void OnTrayToggleQuietHours()
    {
        if (_host is null || _isExiting)
        {
            return;
        }

        try
        {
            SettingsStore settingsStore = Services.GetRequiredService<SettingsStore>();
            AppSettings settings = Services.GetRequiredService<AppSettings>();
            TrayIconService trayIcon = Services.GetRequiredService<TrayIconService>();
            AppDatabase database = Services.GetRequiredService<AppDatabase>();
            DiagnosticsState diagnostics = Services.GetRequiredService<DiagnosticsState>();

            bool next = !settings.QuietHoursEnabled;
            settings.QuietHoursEnabled = next;
            settingsStore.Save(settings);
            trayIcon.UpdateQuietHoursState(next);

            _ = Task.Run(async () =>
            {
                try
                {
                    SpikeEventRecord rec = await database.InsertSpikeEventAsync(
                        category: "quiet_hours",
                        action: next ? "tray_dnd_enabled" : "tray_dnd_disabled",
                        summary: next ? "通过系统托盘开启夜间静默时段" : "通过系统托盘关闭夜间静默时段").ConfigureAwait(false);
                    diagnostics.AddSpikeEvent(rec);
                }
                catch
                {
                    // Ignore secondary logging failure.
                }
            });
        }
        catch (Exception ex)
        {
            System.Diagnostics.Debug.WriteLine($"Failed to toggle quiet hours from tray: {ex}");
        }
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
            _quickAddWindow?.Close();
            _quickAddWindow = null;

            if (_host is not null)
            {
                if (_repoDataChangedHandler is not null)
                {
                    Services.GetRequiredService<TodoRepository>().DataChanged -= _repoDataChangedHandler;
                    _repoDataChangedHandler = null;
                }

                if (_settingsSavedHandler is not null)
                {
                    Services.GetRequiredService<SettingsStore>().SettingsSaved -= _settingsSavedHandler;
                    _settingsSavedHandler = null;
                }

                GlobalHotkeyService hotkey = Services.GetRequiredService<GlobalHotkeyService>();
                hotkey.Dispose();

                ReminderOrchestratorService orchestrator = Services.GetRequiredService<ReminderOrchestratorService>();
                orchestrator.Dispose();

                TrayIconService tray = Services.GetRequiredService<TrayIconService>();
                tray.Dispose();

                NotificationService notifications = Services.GetRequiredService<NotificationService>();
                notifications.Dispose();

                PowerMonitorService power = Services.GetRequiredService<PowerMonitorService>();
                power.Dispose();

                AiAssistantService aiAssistant = Services.GetRequiredService<AiAssistantService>();
                aiAssistant.Dispose();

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
        WriteStartupTrace("HandleRedirectedActivation received");
        HandleExternalWakeSignal();
    }

    internal static void HandleExternalWakeSignal()
    {
        App? app = s_current;
        if (app?._host is null)
        {
            return;
        }

        WriteStartupTrace("HandleExternalWakeSignal -> ShowMainWindow");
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
        builder.Services.AddSingleton(sp => new HlcClock(sp.GetRequiredService<AppSettings>().DeviceId));
        builder.Services.AddSingleton<TodoRepository>();
        builder.Services.AddSingleton<PairingSessionManager>();
        builder.Services.AddSingleton(sp => new SyncProtocolProcessor(
            sp.GetRequiredService<AppDatabase>(),
            sp.GetRequiredService<TodoRepository>(),
            sp.GetRequiredService<PairingSessionManager>(),
            () => sp.GetRequiredService<AppSettings>().DeviceId,
            () => sp.GetRequiredService<AppSettings>().DeviceName));
        builder.Services.AddSingleton<IReminderScheduler>(_ => new InAppReminderScheduler());

        builder.Services.AddSingleton<DiagnosticsState>();
        builder.Services.AddSingleton<AutostartService>();
        builder.Services.AddSingleton<FirewallService>();
        builder.Services.AddSingleton<PowerMonitorService>();
        builder.Services.AddSingleton<GlobalHotkeyService>();
        builder.Services.AddSingleton<NotificationService>();
        builder.Services.AddSingleton<ReminderOrchestratorService>();
        builder.Services.AddSingleton<MdnsAdvertiserService>();
        builder.Services.AddSingleton<UdpDiscoveryService>();
        builder.Services.AddSingleton<TrayIconService>();

        // M4 AI Natural Language & Voice services
        builder.Services.AddSingleton<ISecretProtector, DpapiSecretProtector>();
        builder.Services.AddSingleton(sp => new AiSecretStore(sp.GetRequiredService<ISecretProtector>()));
        builder.Services.AddSingleton(_ => HolidayCalendar.Default);
        builder.Services.AddSingleton(_ => new HttpClient { Timeout = TimeSpan.FromSeconds(45) });
        builder.Services.AddSingleton<LlmTodoClient>();
        builder.Services.AddSingleton<AsrClient>();
        builder.Services.AddSingleton<AiOperationExecutor>();
        builder.Services.AddSingleton<VoiceRecorderService>();
        builder.Services.AddSingleton<AiAssistantService>();

        builder.Services.AddSingleton<LanSyncServerService>();
        builder.Services.AddHostedService(sp => sp.GetRequiredService<LanSyncServerService>());

        builder.Services.AddTransient<TodayViewModel>();
        builder.Services.AddTransient<AllTasksViewModel>();
        builder.Services.AddTransient<TimerViewModel>();
        builder.Services.AddTransient<AiAssistantViewModel>();
        builder.Services.AddTransient<DiagnosticsViewModel>();
        builder.Services.AddTransient<SettingsViewModel>();

        return builder.Build();
    }

    private void OnUnhandledException(object sender, Microsoft.UI.Xaml.UnhandledExceptionEventArgs e)
    {
        LogCrash("unhandled-error", e.Exception.ToString());
    }

    private static void ResetStartupTrace()
    {
        try
        {
            string tracePath = Path.Combine(AppPaths.DefaultDataDirectory, "startup-trace.log");
            Directory.CreateDirectory(AppPaths.DefaultDataDirectory);
            File.WriteAllText(tracePath, string.Empty);
        }
        catch
        {
            // Ignore secondary logging failure.
        }
    }

    internal static void WriteStartupTrace(string message)
    {
        try
        {
            string tracePath = Path.Combine(AppPaths.DefaultDataDirectory, "startup-trace.log");
            Directory.CreateDirectory(AppPaths.DefaultDataDirectory);
            File.AppendAllText(tracePath, $"[{DateTimeOffset.Now:O}] {message}{Environment.NewLine}");
        }
        catch
        {
            // Ignore secondary logging failure.
        }
    }

    private static void LogCrash(string name, string message)
    {
        try
        {
            string crashLog = Path.Combine(AppPaths.DefaultDataDirectory, $"{name}.log");
            Directory.CreateDirectory(AppPaths.DefaultDataDirectory);
            File.AppendAllText(crashLog, $"[{DateTimeOffset.Now:O}] {message}{Environment.NewLine}");
        }
        catch
        {
            // Ignore secondary logging failure.
        }
    }
}
