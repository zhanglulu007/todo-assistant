using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.App.Views;

public sealed partial class TimerPage : Page, IRefreshablePage
{
    private readonly ReminderOrchestratorService _orchestrator;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly DispatcherTimer _tickTimer;
    private readonly DispatcherTimer _reloadDebounceTimer;
    private bool _isActivePage;

    public TimerViewModel ViewModel { get; }

    public TimerPage()
    {
        ViewModel = App.Services.GetRequiredService<TimerViewModel>();
        _orchestrator = App.Services.GetRequiredService<ReminderOrchestratorService>();
        _repository = App.Services.GetRequiredService<TodoRepository>();
        _settings = App.Services.GetRequiredService<AppSettings>();

        InitializeComponent();

        _tickTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        _tickTimer.Tick += (_, _) =>
        {
            if (!_isActivePage || App.MainWindowInstance?.IsUserVisible == false || !ViewModel.HasActiveTimers)
            {
                _tickTimer.Stop();
                return;
            }

            ViewModel.TickTimers();
        };

        // S-10: Coalesce rapid RemindersUpdated bursts into a single reload (150ms).
        _reloadDebounceTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(150) };
        _reloadDebounceTimer.Tick += (_, _) =>
        {
            _reloadDebounceTimer.Stop();
            if (_isActivePage)
            {
                UiSafe.Run(() => ViewModel.LoadAsync(), "刷新计时器");
            }
        };
    }

    public static Visibility BoolToVis(bool value) => value ? Visibility.Visible : Visibility.Collapsed;

    public static Visibility BoolToInverseVis(bool value) => value ? Visibility.Collapsed : Visibility.Visible;

    public Task RefreshAsync() => ViewModel.LoadAsync();

    protected override void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        _isActivePage = true;
        _orchestrator.RemindersUpdated += OnRemindersUpdated;
        _orchestrator.DayChanged += OnDayChanged;
        ViewModel.LoadedStateChanged += OnLoadedStateChanged;
        if (App.MainWindowInstance is MainWindow mainWin)
        {
            mainWin.UserVisibilityChanged += OnWindowVisibilityChanged;
        }

        UpdateTickTimerState();
        UiSafe.Run(() => ViewModel.LoadAsync(), "加载计时器");
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        _isActivePage = false;
        _orchestrator.RemindersUpdated -= OnRemindersUpdated;
        _orchestrator.DayChanged -= OnDayChanged;
        ViewModel.LoadedStateChanged -= OnLoadedStateChanged;
        if (App.MainWindowInstance is MainWindow mainWin)
        {
            mainWin.UserVisibilityChanged -= OnWindowVisibilityChanged;
        }

        _tickTimer.Stop();
        _reloadDebounceTimer.Stop();
    }

    /// <summary>
    /// S-13 / N-14: Run 1s timer strictly when page is active, window is visible, AND there is at least one active timer.
    /// </summary>
    private void UpdateTickTimerState()
    {
        bool windowVisible = App.MainWindowInstance?.IsUserVisible ?? true;
        bool shouldRun = _isActivePage && windowVisible && ViewModel.HasActiveTimers;
        if (shouldRun && !_tickTimer.IsEnabled)
        {
            _tickTimer.Start();
        }
        else if (!shouldRun && _tickTimer.IsEnabled)
        {
            _tickTimer.Stop();
        }
    }

    private void OnLoadedStateChanged(object? sender, EventArgs e)
    {
        UpdateTickTimerState();
    }

    private void OnWindowVisibilityChanged(object? sender, bool isVisible)
    {
        UpdateTickTimerState();
        if (isVisible && _isActivePage)
        {
            UiSafe.Run(() => ViewModel.LoadAsync(), "恢复前台刷新计时");
        }
    }

    private void OnRemindersUpdated(object? sender, EventArgs e)
    {
        if (!_isActivePage || ViewModel.ShouldSuppressExternalReload)
        {
            return;
        }

        DispatcherQueue.TryEnqueue(() =>
        {
            if (_isActivePage && !ViewModel.ShouldSuppressExternalReload)
            {
                _reloadDebounceTimer.Stop();
                _reloadDebounceTimer.Start();
            }
        });
    }

    private void OnDayChanged(object? sender, EventArgs e)
    {
        if (!_isActivePage)
        {
            return;
        }

        DispatcherQueue.TryEnqueue(() =>
        {
            if (_isActivePage)
            {
                UiSafe.Run(() => ViewModel.LoadAsync(), "跨日刷新计时");
            }
        });
    }

    private void TemplateTile_Loaded(object sender, RoutedEventArgs e)
    {
        if (sender is UIElement el)
        {
            MotionHelper.AttachHoverScale(el, hoverScale: 1.012f, pressScale: 0.99f);
        }
    }

    private void NewTimerTemplate_Click(object sender, RoutedEventArgs e)
    {
        UiSafe.Run(async () =>
        {
            DialogService dialogService = App.Services.GetRequiredService<DialogService>();
            var dialog = new TaskEditorDialog(_repository, _settings, initialTriggerType: TriggerType.Timer);
            if (await dialogService.ShowAsync(dialog, this) is null)
            {
                return;
            }

            if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
            {
                await ViewModel.LoadAsync();
            }
        }, "新建计时模板");
    }

    private async Task OpenEditTemplateAsync(TaskListDisplayItem item)
    {
        DialogService dialogService = App.Services.GetRequiredService<DialogService>();
        var dialog = new TaskEditorDialog(_repository, _settings, item.Task);
        if (await dialogService.ShowAsync(dialog, this) is null)
        {
            return;
        }

        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            await ViewModel.LoadAsync();
        }
    }

    private void TemplateBody_Tapped(object sender, TappedRoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
        {
            UiSafe.Run(() => OpenEditTemplateAsync(item), "编辑计时模板");
        }
    }

    private void StartTemplate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: TaskListDisplayItem item } anchor)
        {
            return;
        }

        // N-26: If this template already has a running timer, confirm before starting a parallel instance.
        if (item.IsRunningTimer || ViewModel.IsTemplateRunning(item.TaskId))
        {
            ConfirmFlyoutHelper.ShowDestructiveConfirm(
                anchor,
                title: $"已有一个「{item.Title}」在计时",
                description: "确定要再同时开启一个倒计时吗？",
                confirmText: "再开一个",
                onConfirmedAsync: () => StartTemplateSafeAsync(anchor as Control, item));
            return;
        }

        UiSafe.Run(() => StartTemplateSafeAsync(anchor as Control, item), "开始计时");
    }

    private async Task StartTemplateSafeAsync(Control? button, TaskListDisplayItem item)
    {
        await UiSafe.RunOnceAsync($"start-timer:{item.TaskId}", async () =>
        {
            if (button is not null)
            {
                button.IsEnabled = false;
            }

            try
            {
                await ViewModel.StartTimerAsync(item.TaskId, item.Title);
            }
            finally
            {
                if (button is not null)
                {
                    button.IsEnabled = true;
                }
            }
        }, "开始计时");
    }

    private void EditTemplate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
        {
            UiSafe.Run(() => OpenEditTemplateAsync(item), "编辑计时模板");
        }
    }

    private void DeleteTemplate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item } anchor)
        {
            ConfirmFlyoutHelper.ShowDestructiveConfirm(
                anchor,
                title: "确认删除此计时模板？",
                description: $"将移除模板「{item.Title}」。",
                confirmText: "确认删除",
                onConfirmedAsync: () => ViewModel.DeleteTemplateAsync(item.TaskId, item.Title));
        }
    }

    private void ActiveTimerDone_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ActiveTimerDisplayItem item })
        {
            UiSafe.Run(() => UiSafe.RunOnceAsync($"done:{item.OccurrenceId}", () => ViewModel.CompleteTimerAsync(item.OccurrenceId, item.Title), "完成计时"), "完成计时");
        }
    }

    private void ActiveTimerExtend10_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ActiveTimerDisplayItem item })
        {
            UiSafe.Run(() => ViewModel.ExtendTenMinutesAsync(item.OccurrenceId), "延长计时");
        }
    }

    private void ActiveTimerCancel_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ActiveTimerDisplayItem item } anchor)
        {
            ConfirmFlyoutHelper.ShowDestructiveConfirm(
                anchor,
                title: "取消进行中的倒计时？",
                description: $"「{item.Title}」的本次倒计时将立即停止。",
                confirmText: "确认取消",
                onConfirmedAsync: () => ViewModel.CancelTimerAsync(item.OccurrenceId, item.Title));
        }
    }

    private void QuickLaunchTimer_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: string minStr } btn && int.TryParse(minStr, out int minutes))
        {
            // N-26 + F-23: Single-flight button disable guard + ad-hoc local timer (no permanent template!).
            UiSafe.Run(() => UiSafe.RunOnceAsync($"quick-timer:{minutes}", async () =>
            {
                btn.IsEnabled = false;
                try
                {
                    await ViewModel.QuickStartAdHocTimerAsync(minutes);
                }
                finally
                {
                    btn.IsEnabled = true;
                }
            }, "启动临时倒计时"), "启动临时倒计时");
        }
    }

    private void StarterTemplate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: string raw } btn)
        {
            string[] parts = raw.Split('|');
            if (parts.Length == 2 && int.TryParse(parts[1], out int minutes))
            {
                UiSafe.Run(() => UiSafe.RunOnceAsync($"starter:{raw}", async () =>
                {
                    btn.IsEnabled = false;
                    try
                    {
                        await ViewModel.CreateStarterTemplateAsync(parts[0], minutes);
                    }
                    finally
                    {
                        btn.IsEnabled = true;
                    }
                }, "添加常用模板"), "添加常用模板");
            }
        }
    }
}
