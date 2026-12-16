using System.Diagnostics;
using System.Runtime.InteropServices;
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
using TodoAssistant.Presentation;

namespace TodoAssistant.App;

public partial class App : Application
{
    private static App? s_current;

    private IHost? _host;
    private MainWindow? _mainWindow;
    private QuickAddWindow? _quickAddWindow;
    private TrayMiniPanelWindow? _trayMiniPanel;
    private EventHandler? _repoDataChangedHandler;
    private EventHandler<AppSettings>? _settingsSavedHandler;
    private EventHandler? _taskbarCreatedHandler;
    private EventHandler? _taskbarButtonCreatedHandler;
    private Timer? _dbMaintenanceTimer;
    private DateTimeOffset _lastExternalActionHandledUtc = DateTimeOffset.MinValue;
    private bool _isExiting;

    public static bool IsHostAvailable => s_current?._host is not null && !s_current._isExiting;

    public static IServiceProvider Services =>
        s_current?._host?.Services
        ?? throw new InvalidOperationException("Application host has not been initialized.");

    public static MainWindow? MainWindowInstance => s_current?._mainWindow;

    public static void ShowQuickAddGlobal() => s_current?.ShowQuickAddWindow();

    internal static void WriteCrashLog(string name, Exception ex) =>
        LogCrash(name, ex.ToString());

    internal static void ShowGlobalBanner(
        string message,
        Microsoft.UI.Xaml.Controls.InfoBarSeverity severity = Microsoft.UI.Xaml.Controls.InfoBarSeverity.Informational)
    {
        MainWindow.ShowGlobalBanner(message, severity: severity);
    }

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
            _trayMiniPanel?.ApplyTheme(theme);
            return;
        }

        DiagnosticsState diagnostics = Services.GetRequiredService<DiagnosticsState>();
        diagnostics.RunOnUi(() =>
        {
            _mainWindow?.ApplyTheme(theme);
            _quickAddWindow?.ApplyTheme(theme);
            _trayMiniPanel?.ApplyTheme(theme);
            Services.GetService<FloatingTimerManager>()?.ApplyTheme(theme);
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
            TaskbarIntegrationService taskbar = Services.GetRequiredService<TaskbarIntegrationService>();

            if (!Program.IsIsolatedDataDir && autostartService.RefreshPathIfEnabled())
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
            notificationService.Initialize(skipComRegistration: Program.IsIsolatedDataDir);

            // Create main window immediately and activate FIRST before H.NotifyIcon / async background work.
            bool launchedForOverlayAction = !string.IsNullOrWhiteSpace(Program.InitialAction) &&
                                            (Program.InitialAction.Equals("quickadd", StringComparison.OrdinalIgnoreCase) ||
                                             Program.InitialAction.StartsWith("timer:", StringComparison.OrdinalIgnoreCase));
            bool showWindow = !Program.StartInBackground && !Program.StartedFromToast && !launchedForOverlayAction;
            _mainWindow = new MainWindow(diagnostics, powerMonitor, deferInitialNavigation: !showWindow);
            _mainWindow.ApplyTheme(ParseElementTheme(settings.ThemeMode));
            _mainWindow.ClosingToTrayRequested += () =>
            {
                if (_isExiting)
                {
                    return true;
                }

                // P1-15: Cancel immediate window destruction and let ExitApplicationAsync complete graceful
                // scheduler/Kestrel/WS shutdown before ForceClose() + Exit() in its finally block.
                if (string.Equals(settings.CloseWindowBehavior, "exit", StringComparison.OrdinalIgnoreCase))
                {
                    _ = ExitApplicationAsync();
                    return false;
                }

                // Ensure tray icon exists before hiding to tray; if still unavailable (e.g. headless session),
                // exit cleanly rather than stranding an unreachable hidden process.
                if (!trayIcon.EnsureCreated())
                {
                    _ = ExitApplicationAsync();
                    return false;
                }

                // I-14: On first hide-to-tray, send a one-time Toast explaining background reminders & tray icon.
                if (!settings.HasShownCloseToTrayTip && !Program.IsIsolatedDataDir)
                {
                    settings.HasShownCloseToTrayTip = true;
                    try { settingsStore.Save(settings); } catch { }
                    _ = Task.Run(async () =>
                    {
                        try
                        {
                            await notificationService.SendActionConfirmationToastAsync(
                                "待办助手仍在后台运行",
                                "提醒和局域网同步会继续在系统托盘工作，可在「设置 → 通用」更改关闭窗口行为。").ConfigureAwait(false);
                        }
                        catch { }
                    });
                }

                return false;
            };

            // Attach global configurable hotkey on main HWND (skip in isolated data-dir mode to avoid colliding with production instance).
            if (!Program.IsIsolatedDataDir)
            {
                hotkeyService.HotkeyPressed += (_, _) => ShowQuickAddWindow();
                hotkeyService.StatusChanged += (_, _) =>
                {
                    trayIcon.UpdateHotkeyHint(hotkeyService.ActiveHintOrNull);
                    _mainWindow?.UpdateHotkeyHint(hotkeyService.ActiveHintOrNull);
                };
                hotkeyService.Attach(_mainWindow.WindowHandle, settings.QuickAddHotkeyEnabled, settings.QuickAddHotkey);
                trayIcon.UpdateHotkeyHint(hotkeyService.ActiveHintOrNull);
                _mainWindow.UpdateHotkeyHint(hotkeyService.ActiveHintOrNull);
            }
            else
            {
                hotkeyService.MarkIsolatedMode();
            }
            WriteStartupTrace($"MainWindow created: {_mainWindow.GetWindowDiagnosticSummary()}");

            // F-21: Attach Taskbar AUMID/Relaunch props & overlay icon listener.
            taskbar.AttachWindow(_mainWindow.WindowHandle);
            _taskbarButtonCreatedHandler = (_, _) => taskbar.OnTaskbarButtonCreated();
            powerMonitor.TaskbarButtonCreated += _taskbarButtonCreatedHandler;

            // Show and activate main window IMMEDIATELY (before TaskbarIcon.ForceCreate) so WinUI XAML paints reliably.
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

            if (database.IsReadOnlyFallback)
            {
                _mainWindow.ShowBanner(
                    "数据库迁移未完成，当前以只读保护模式启动，原数据已自动备份。",
                    title: "只读保护模式",
                    severity: Microsoft.UI.Xaml.Controls.InfoBarSeverity.Error,
                    autoDismissMs: 0,
                    technicalDetails: database.MigrationErrorMessage);
            }

            // Initialize system tray icon AFTER MainWindow.Activate() so H.NotifyIcon never interferes with initial XAML island setup.
            if (!Program.DisableTray)
            {
                trayIcon.Initialize(
                    onOpenWindow: ShowMainWindow,
                    onQuickAdd: ShowQuickAddWindow,
                    onStartTimer: OnTrayStartTimer,
                    onToggleQuietHours: OnTrayToggleQuietHours,
                    onExit: () => _ = ExitApplicationAsync(),
                    quietHoursEnabled: settings.QuietHoursEnabled,
                    quietHoursPolicy: settings.GetQuietHoursPolicy(),
                    onLeftClickTray: OnTrayLeftClick);

                // S-35: Automatically recreate tray icon if Explorer restarts.
                _taskbarCreatedHandler = (_, _) => trayIcon.RecreateAfterTaskbarReset();
                powerMonitor.TaskbarCreated += _taskbarCreatedHandler;

                WriteStartupTrace($"TrayIcon initialized created={trayIcon.IsCreated} status={trayIcon.StatusText}");
            }
            else
            {
                WriteStartupTrace("TrayIcon skipped (--no-tray)");
            }

            _repoDataChangedHandler = (_, _) => _ = RefreshTrayTimerTemplatesAsync();
            repository.DataChanged += _repoDataChangedHandler;

            _settingsSavedHandler = (_, updated) =>
            {
                trayIcon.UpdateQuietHoursPolicy(updated.GetQuietHoursPolicy());
                ApplyThemeToWindows(updated.ThemeMode);
            };
            settingsStore.SettingsSaved += _settingsSavedHandler;

            _ = RefreshTrayTimerTemplatesAsync();

            // Start M1 Reminder Orchestrator & embedded Kestrel + mDNS server asynchronously.
            await orchestrator.StartAsync();
            await _host.StartAsync();

            // S-37: Refresh firewall status with actual bound port + fallback info and LAN IPs off UI thread.
            LanSyncServerService syncServer = Services.GetRequiredService<LanSyncServerService>();
            _ = Task.Run(() =>
            {
                int expectedTcp = syncServer.BoundPort > 0 ? syncServer.BoundPort : settings.SyncPort;
                FirewallStatusSnapshot fw = firewallService.CheckStatus(
                    expectedTcpPort: expectedTcp,
                    expectedUdpPort: settings.UdpDiscoveryPort,
                    usedFallbackPort: syncServer.UsedFallbackPort,
                    preferredPort: syncServer.PreferredPort);
                diagnostics.RunOnUi(() =>
                {
                    diagnostics.FirewallTcpRuleExists = fw.TcpRuleExists;
                    diagnostics.FirewallUdpRuleExists = fw.UdpRuleExists;
                    diagnostics.FirewallStatusText = fw.SummaryText;
                    diagnostics.NetworkProfileWarning = fw.ProfileWarningText;
                    _mainWindow?.UpdateSettingsHealthDot();
                });
                diagnostics.RefreshLanAddresses();
            });

            // S-14: Periodic database maintenance every 6 hours (first pass after 30s).
            _dbMaintenanceTimer = new Timer(_ =>
            {
                _ = Task.Run(async () =>
                {
                    try
                    {
                        await database.MaintainDatabaseAsync().ConfigureAwait(false);
                    }
                    catch
                    {
                        // Non-fatal background maintenance.
                    }
                });
            }, null, dueTime: TimeSpan.FromSeconds(30), period: TimeSpan.FromHours(6));

            WriteStartupTrace($"Host started cleanly. Window={_mainWindow.GetWindowDiagnosticSummary()}");

            // F-14 & F-17: Start daily automatic SQLite snapshots and weekly read-only update check.
            BackupAndSnapshotService backupService = Services.GetRequiredService<BackupAndSnapshotService>();
            backupService.StartDailySchedule();

            UpdateCheckService updateChecker = Services.GetRequiredService<UpdateCheckService>();
            updateChecker.StateChanged += (_, _) => _mainWindow?.UpdateSettingsHealthDot();
            updateChecker.StartBackgroundSchedule();

            // F-21: Dispatch initial Jump List action if cold-started with --action=...
            if (!string.IsNullOrWhiteSpace(Program.InitialAction))
            {
                DispatchExternalAction(Program.InitialAction);
            }
            else if (showWindow && !settings.HasCompletedOnboarding && !Program.IsIsolatedDataDir)
            {
                // F-11: Present first-launch onboarding wizard once after main window paints.
                _ = Task.Run(async () =>
                {
                    await Task.Delay(350).ConfigureAwait(false);
                    diagnostics.RunOnUi(() =>
                    {
                        if (_mainWindow is not null && !_isExiting)
                        {
                            UiSafe.Run(() => _mainWindow.ShowOnboardingDialogAsync(), "首次使用引导");
                        }
                    });
                });
            }
        }
        catch (Exception ex)
        {
            System.Diagnostics.Debug.WriteLine($"Fatal error during App.OnLaunched: {ex}");
            string logPath = LogCrash("startup-error", ex.ToString());
            // N-36: Never exit silently on startup error — display a native Win32 dialog with log path and option to open data dir.
            ShowStartupErrorDialog(ex, logPath);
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

    private void OnTrayLeftClick()
    {
        if (_host is null || _isExiting)
        {
            return;
        }

        AppSettings settings = Services.GetRequiredService<AppSettings>();
        if (!settings.ExperimentalTrayPanel)
        {
            ShowMainWindow();
            return;
        }

        DiagnosticsState diagnostics = Services.GetRequiredService<DiagnosticsState>();
        diagnostics.RunOnUi(() =>
        {
            if (_trayMiniPanel is null)
            {
                TodoRepository repo = Services.GetRequiredService<TodoRepository>();
                _trayMiniPanel = new TrayMiniPanelWindow(repo, settings, diagnostics, ShowMainWindow);
                _trayMiniPanel.ApplyTheme(ParseElementTheme(settings.ThemeMode));
            }

            _trayMiniPanel.TogglePanel();
        });
    }

    private void DispatchExternalAction(string action)
    {
        if (_host is null || _isExiting || string.IsNullOrWhiteSpace(action))
        {
            return;
        }

        _lastExternalActionHandledUtc = DateTimeOffset.UtcNow;
        string trimmed = action.Trim();
        WriteStartupTrace($"DispatchExternalAction: {trimmed}");

        if (string.Equals(trimmed, "quickadd", StringComparison.OrdinalIgnoreCase))
        {
            ShowQuickAddWindow();
            return;
        }

        if (string.Equals(trimmed, "new", StringComparison.OrdinalIgnoreCase))
        {
            ShowMainWindow();
            DiagnosticsState diagnostics = Services.GetRequiredService<DiagnosticsState>();
            diagnostics.RunOnUi(() =>
            {
                if (_mainWindow is not null)
                {
                    UiSafe.Run(() => _mainWindow.OpenNewTaskDialogAsync(), "新建待办");
                }
            });
            return;
        }

        if (trimmed.StartsWith("timer:", StringComparison.OrdinalIgnoreCase))
        {
            string taskId = trimmed["timer:".Length..].Trim();
            if (!string.IsNullOrEmpty(taskId))
            {
                _ = Task.Run(async () =>
                {
                    try
                    {
                        TodoRepository repo = Services.GetRequiredService<TodoRepository>();
                        TaskItem? target = await repo.GetTaskByIdAsync(taskId).ConfigureAwait(false);
                        if (target is not null && !target.Deleted)
                        {
                            OnTrayStartTimer(target);
                        }
                    }
                    catch
                    {
                        // Non-fatal Jump List timer trigger failure.
                    }
                });
            }

            return;
        }

        ShowMainWindow();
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
            TaskbarIntegrationService taskbar = Services.GetRequiredService<TaskbarIntegrationService>();

            IReadOnlyList<TimerTemplateWithMeta> templatesWithMeta = await repository.GetTimerTemplatesWithMetaAsync().ConfigureAwait(false);
            List<TaskItem> templates = templatesWithMeta.Select(t => t.Template.Task).ToList();
            trayIcon.UpdateTimerTemplates(templates);
            taskbar.UpdateJumpList(templates);

            TodayViewData today = await repository.GetTodayViewAsync().ConfigureAwait(false);
            trayIcon.UpdateTodayTasksMenu(today.Overdue.Concat(today.TodayActive).ToList());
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
                // N-58: Notify user via Toast instead of swallowing tray timer failure silently.
                try
                {
                    NotificationService notifications = Services.GetRequiredService<NotificationService>();
                    await notifications.SendActionConfirmationToastAsync(
                        "启动计时失败",
                        $"无法启动「{template.Title}」，请打开待办助手查看。").ConfigureAwait(false);
                }
                catch
                {
                    // Best-effort failure notification.
                }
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
            trayIcon.UpdateQuietHoursPolicy(settings.GetQuietHoursPolicy());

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

            _trayMiniPanel?.ForceClose();
            _trayMiniPanel = null;

            _dbMaintenanceTimer?.Dispose();
            _dbMaintenanceTimer = null;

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

                if (_taskbarCreatedHandler is not null)
                {
                    Services.GetRequiredService<PowerMonitorService>().TaskbarCreated -= _taskbarCreatedHandler;
                    _taskbarCreatedHandler = null;
                }

                if (_taskbarButtonCreatedHandler is not null)
                {
                    Services.GetRequiredService<PowerMonitorService>().TaskbarButtonCreated -= _taskbarButtonCreatedHandler;
                    _taskbarButtonCreatedHandler = null;
                }

                // P2-13: Dispose UI-thread-bound Win32/COM hooks while HWND is still alive (each is idempotent),
                // then let DI host asynchronously dispose all remaining singletons once without blocking UI thread.
                Services.GetService<FloatingTimerManager>()?.Dispose();
                Services.GetService<TaskbarIntegrationService>()?.Dispose();
                Services.GetService<PowerMonitorService>()?.Dispose();
                Services.GetService<GlobalHotkeyService>()?.Dispose();
                Services.GetService<TrayIconService>()?.Dispose();

                IReminderScheduler scheduler = Services.GetRequiredService<IReminderScheduler>();
                await scheduler.StopAsync();

                IHost hostToDispose = _host;
                await StopAndDisposeHostAsync(hostToDispose);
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

    /// <summary>
    /// F-14: Safely stops all database-touching services, creates a .pre-restore backup, restores the
    /// selected SQLite snapshot, schedules a delayed clean relaunch, and exits the current process.
    /// </summary>
    public static Task RestoreDatabaseSnapshotAndRestartAsync(string snapshotPath) =>
        s_current is null
            ? Task.CompletedTask
            : s_current.RestoreSnapshotAndRestartInternalAsync(snapshotPath);

    private async Task RestoreSnapshotAndRestartInternalAsync(string snapshotPath)
    {
        if (_host is null || _isExiting)
        {
            return;
        }

        _isExiting = true;
        bool restored = false;
        try
        {
            _quickAddWindow?.Close();
            _quickAddWindow = null;
            _trayMiniPanel?.ForceClose();
            _trayMiniPanel = null;
            _dbMaintenanceTimer?.Dispose();
            _dbMaintenanceTimer = null;

            AppDatabase database = Services.GetRequiredService<AppDatabase>();

            // P2-13: Dispose UI-bound resources first, stop background orchestrator/scheduler & host cleanly,
            // then swap SQLite snapshot once all DB-touching services are stopped.
            Services.GetService<FloatingTimerManager>()?.Dispose();
            Services.GetService<TaskbarIntegrationService>()?.Dispose();
            Services.GetService<PowerMonitorService>()?.Dispose();
            Services.GetService<GlobalHotkeyService>()?.Dispose();
            Services.GetService<TrayIconService>()?.Dispose();
            Services.GetService<ReminderOrchestratorService>()?.Dispose();
            Services.GetService<BackupAndSnapshotService>()?.Dispose();

            IReminderScheduler scheduler = Services.GetRequiredService<IReminderScheduler>();
            await scheduler.StopAsync();

            IHost hostToDispose = _host;
            using (var cts = new CancellationTokenSource(TimeSpan.FromSeconds(5)))
            {
                await hostToDispose.StopAsync(cts.Token);
            }

            // Now no live DB connections remain — swap SQLite snapshot safely.
            await database.RestoreFromSnapshotAsync(snapshotPath);
            restored = true;

            await DisposeHostAsync(hostToDispose);
            _host = null;

            ScheduleDelayedRelaunch();
        }
        catch (Exception ex)
        {
            string logPath = LogCrash("snapshot-restore-error", ex.ToString());
            ShowStartupErrorDialog(ex, logPath);
            if (!restored)
            {
                ScheduleDelayedRelaunch();
            }
        }
        finally
        {
            _mainWindow?.ForceClose();
            Exit();
        }
    }

    private static async Task StopAndDisposeHostAsync(IHost host)
    {
        WriteStartupTrace("Shutdown: host.StopAsync begin");
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        await host.StopAsync(cts.Token);
        WriteStartupTrace("Shutdown: host.StopAsync done; DisposeHostAsync begin");
        await DisposeHostAsync(host);
        WriteStartupTrace("Shutdown: DisposeHostAsync done");
    }

    private static async Task DisposeHostAsync(IHost host)
    {
        if (host is IAsyncDisposable asyncHost)
        {
            await asyncHost.DisposeAsync();
        }
        else
        {
            await Task.Run(host.Dispose);
        }
    }

    private static void ScheduleDelayedRelaunch()
    {
        try
        {
            string? exePath = Environment.ProcessPath;
            if (string.IsNullOrWhiteSpace(exePath) || !File.Exists(exePath))
            {
                return;
            }

            string extraArgs = Program.IsIsolatedDataDir && !string.IsNullOrWhiteSpace(Program.DataDirectory)
                ? $" --data-dir \"{Program.DataDirectory}\""
                : string.Empty;

            // Wait ~2s for the current single-instance registration to release, then relaunch cleanly.
            var psi = new ProcessStartInfo
            {
                FileName = "cmd.exe",
                Arguments = $"/c ping -n 3 127.0.0.1 >nul & start \"\" \"{exePath}\"{extraArgs}",
                CreateNoWindow = true,
                UseShellExecute = false
            };
            Process.Start(psi);
        }
        catch
        {
            // Non-fatal: user can launch manually if delayed spawn fails.
        }
    }

    internal static void HandleRedirectedActivation(AppActivationArguments e)
    {
        WriteStartupTrace("HandleRedirectedActivation received");
        App? app = s_current;
        if (app is not null &&
            (DateTimeOffset.UtcNow - app._lastExternalActionHandledUtc).TotalMilliseconds < 1500)
        {
            WriteStartupTrace("HandleRedirectedActivation suppressed (recent external action already handled)");
            return;
        }

        HandleExternalWakeSignal();
    }

    internal static void HandleExternalWakeSignal()
    {
        App? app = s_current;
        if (app?._host is null)
        {
            return;
        }

        string? pendingAction = Program.ConsumePendingExternalAction();
        if (!string.IsNullOrWhiteSpace(pendingAction))
        {
            app.DispatchExternalAction(pendingAction);
            return;
        }

        // P2-11: Suppress duplicate ShowMainWindow when RedirectActivationToAsync already consumed .pending-action.
        if ((DateTimeOffset.UtcNow - app._lastExternalActionHandledUtc).TotalMilliseconds < 1500)
        {
            WriteStartupTrace("HandleExternalWakeSignal suppressed (recent external action already handled)");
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

        string? dataDir = Program.DataDirectory;

        // E-08 + P1-13: Lightweight rolling file logger (<dataDir>/logs/app-YYYYMMDD.log, 5 MB × 5 files).
        // Explicitly allow Trace/Debug to reach RollingFileLoggerProvider so runtime MinimumLevel toggling works.
        var fileLoggerProvider = new RollingFileLoggerProvider(AppPaths.GetLogsDirectory(dataDir));
        builder.Logging.AddProvider(fileLoggerProvider);
        builder.Logging.AddFilter<RollingFileLoggerProvider>(null, LogLevel.Trace);
        builder.Services.AddSingleton(fileLoggerProvider);

        // S-29: Register DPAPI secret protector before AppDatabase so sync_peers secrets are encrypted at rest.
        builder.Services.AddSingleton<ISecretProtector, DpapiSecretProtector>();

        builder.Services.AddSingleton(_ => new SettingsStore(dataDir));
        builder.Services.AddSingleton(sp => sp.GetRequiredService<SettingsStore>().LoadOrCreate());
        builder.Services.AddSingleton(sp => new AppDatabase(
            AppPaths.GetDatabasePath(dataDir),
            sp.GetRequiredService<ISecretProtector>()));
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
        builder.Services.AddSingleton<DialogService>();
        builder.Services.AddSingleton<UndoService>();
        builder.Services.AddSingleton<BannerQueueService>();
        builder.Services.AddSingleton<PlanFilterState>();
        builder.Services.AddSingleton(_ => new AiConversationStore(AppPaths.GetAiTurnsPath(dataDir)));
        builder.Services.AddSingleton<AutostartService>();
        builder.Services.AddSingleton<FirewallService>();
        builder.Services.AddSingleton<PowerMonitorService>();
        builder.Services.AddSingleton<GlobalHotkeyService>();
        builder.Services.AddSingleton<NotificationService>();
        builder.Services.AddSingleton<ReminderOrchestratorService>();
        builder.Services.AddSingleton<MdnsAdvertiserService>();
        builder.Services.AddSingleton<UdpDiscoveryService>();
        builder.Services.AddSingleton<TrayIconService>();
        builder.Services.AddSingleton<TaskbarIntegrationService>();
        builder.Services.AddSingleton<FloatingTimerManager>();
        builder.Services.AddSingleton<BackupAndSnapshotService>();
        builder.Services.AddSingleton<UpdateCheckService>();

        // M4 AI Natural Language & Voice services
        builder.Services.AddSingleton(sp => new AiSecretStore(sp.GetRequiredService<ISecretProtector>(), dataDir));
        builder.Services.AddSingleton(_ => HolidayCalendar.Default);
        builder.Services.AddSingleton(_ => new HttpClient { Timeout = TimeSpan.FromSeconds(45) });
        builder.Services.AddSingleton<LlmTodoClient>();
        builder.Services.AddSingleton<AsrClient>();
        builder.Services.AddSingleton<AiOperationExecutor>();
        builder.Services.AddSingleton<VoiceRecorderService>();
        builder.Services.AddSingleton<AiAssistantService>();

        builder.Services.AddSingleton<LanSyncServerService>();
        builder.Services.AddHostedService(sp => sp.GetRequiredService<LanSyncServerService>());

        // E-06 / N-38: Singleton ViewModels + NavigationCacheMode keep tab switching <= 120ms and preserve filters.
        builder.Services.AddSingleton<TodayViewModel>();
        builder.Services.AddSingleton<AllTasksViewModel>();
        builder.Services.AddSingleton<TimerViewModel>();
        builder.Services.AddSingleton<AiAssistantViewModel>();
        builder.Services.AddSingleton<DiagnosticsViewModel>();
        builder.Services.AddSingleton<SettingsViewModel>();

        return builder.Build();
    }

    private void OnUnhandledException(object sender, Microsoft.UI.Xaml.UnhandledExceptionEventArgs e)
    {
        LogCrash("unhandled-error", e.Exception.ToString());

        // N-37: Recover gracefully from non-fatal UI exceptions instead of hard-crashing the app.
        if (e.Exception is not (OutOfMemoryException or StackOverflowException or AccessViolationException))
        {
            e.Handled = true;
            try
            {
                if (_mainWindow is not null)
                {
                    MainWindow.ShowGlobalBanner(
                        "操作遇到意外错误，已记录到错误日志。如问题持续请打开系统诊断查看。",
                        title: "发生异常",
                        severity: Microsoft.UI.Xaml.Controls.InfoBarSeverity.Error);
                }
            }
            catch
            {
                // Avoid recursive UI failure inside exception handler.
            }
        }
    }

    private static void ResetStartupTrace()
    {
        try
        {
            string dir = Program.EffectiveDataDirectory;
            string tracePath = Path.Combine(dir, "startup-trace.log");
            Directory.CreateDirectory(dir);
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
            string dir = Program.EffectiveDataDirectory;
            string tracePath = Path.Combine(dir, "startup-trace.log");
            Directory.CreateDirectory(dir);
            File.AppendAllText(tracePath, $"[{DateTimeOffset.Now:O}] {message}{Environment.NewLine}");
        }
        catch
        {
            // Ignore secondary logging failure.
        }
    }

    private static string LogCrash(string name, string message)
    {
        string dir = Program.EffectiveDataDirectory;
        char[] invalid = Path.GetInvalidFileNameChars();
        string safeName = string.Concat(name.Select(ch => Array.IndexOf(invalid, ch) >= 0 ? '_' : ch));
        if (string.IsNullOrWhiteSpace(safeName))
        {
            safeName = "error";
        }

        string crashLog = Path.Combine(dir, $"{safeName}.log");
        try
        {
            Directory.CreateDirectory(dir);
            File.AppendAllText(crashLog, $"[{DateTimeOffset.Now:O}] {message}{Environment.NewLine}");
        }
        catch
        {
            // Ignore secondary logging failure.
        }

        return crashLog;
    }

    private static void ShowStartupErrorDialog(Exception ex, string logPath)
    {
        try
        {
            const uint MbYesNo = 0x00000004;
            const uint MbIconError = 0x00000010;
            const int IdYes = 6;

            string text =
                "待办助手启动时遇到问题，无法正常打开。\n\n" +
                $"错误日志已保存至：\n{logPath}\n\n" +
                "是否立即打开本地数据目录以便排查？";

            int res = MessageBoxW(IntPtr.Zero, text, "待办助手 · 启动失败", MbYesNo | MbIconError);
            if (res == IdYes)
            {
                string dir = Program.EffectiveDataDirectory;
                Directory.CreateDirectory(dir);
                Process.Start(new ProcessStartInfo("explorer.exe", $"\"{dir}\"") { UseShellExecute = true });
            }
        }
        catch
        {
            // Best effort.
        }
    }

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int MessageBoxW(IntPtr hWnd, string lpText, string lpCaption, uint uType);
}
