using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Settings;
using Windows.System;

namespace TodoAssistant.App.Views;

public sealed partial class TodayPage : Page, IRefreshablePage
{
    private readonly ReminderOrchestratorService _orchestrator;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly DispatcherTimer _tickTimer;
    private readonly DispatcherTimer _reloadDebounceTimer;
    private bool _isActivePage;

    public TodayViewModel ViewModel { get; }

    public TodayPage()
    {
        ViewModel = App.Services.GetRequiredService<TodayViewModel>();
        _orchestrator = App.Services.GetRequiredService<ReminderOrchestratorService>();
        _repository = App.Services.GetRequiredService<TodoRepository>();
        _settings = App.Services.GetRequiredService<AppSettings>();

        InitializeComponent();

        _tickTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        _tickTimer.Tick += OnSmartTick;

        // S-10: Coalesce rapid RemindersUpdated bursts into a single reload (150ms).
        _reloadDebounceTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(150) };
        _reloadDebounceTimer.Tick += (_, _) =>
        {
            _reloadDebounceTimer.Stop();
            if (_isActivePage)
            {
                UiSafe.Run(() => ViewModel.LoadAsync(), "刷新今日待办");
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
        ViewModel.LoadedStateChanged += OnViewModelLoadedStateChanged;
        if (App.MainWindowInstance is MainWindow mainWin)
        {
            mainWin.UserVisibilityChanged += OnWindowVisibilityChanged;
        }

        UpdateTickTimerCadence();
        UiSafe.Run(() => ViewModel.LoadAsync(), "加载今日待办");
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        _isActivePage = false;
        _orchestrator.RemindersUpdated -= OnRemindersUpdated;
        _orchestrator.DayChanged -= OnDayChanged;
        ViewModel.LoadedStateChanged -= OnViewModelLoadedStateChanged;
        if (App.MainWindowInstance is MainWindow mainWin)
        {
            mainWin.UserVisibilityChanged -= OnWindowVisibilityChanged;
        }

        _tickTimer.Stop();
        _reloadDebounceTimer.Stop();
    }

    private void OnSmartTick(object? sender, object e)
    {
        if (!_isActivePage || App.MainWindowInstance?.IsUserVisible == false)
        {
            _tickTimer.Stop();
            return;
        }

        if (ViewModel.HasActiveTimers)
        {
            ViewModel.TickTimers();
        }
        else
        {
            ViewModel.RefreshTimeLabels();
            UpdateTickTimerCadence();
        }
    }

    /// <summary>
    /// S-13 / N-14: Zero-idle tray policy:
    /// - Hidden to tray or inactive page -> STOP timer completely (0 ticks/hr);
    /// - Visible + active timers -> 1s countdown cadence;
    /// - Visible + no active timers -> align to minute boundary (60s) to refresh labels without busy-ticking.
    /// </summary>
    private void UpdateTickTimerCadence()
    {
        bool windowVisible = App.MainWindowInstance?.IsUserVisible ?? true;
        if (!_isActivePage || !windowVisible)
        {
            _tickTimer.Stop();
            return;
        }

        if (ViewModel.HasActiveTimers)
        {
            TimeSpan oneSec = TimeSpan.FromSeconds(1);
            if (_tickTimer.Interval != oneSec || !_tickTimer.IsEnabled)
            {
                _tickTimer.Stop();
                _tickTimer.Interval = oneSec;
                _tickTimer.Start();
            }
        }
        else
        {
            int secsToNextMin = Math.Max(1, 60 - DateTimeOffset.Now.Second);
            _tickTimer.Stop();
            _tickTimer.Interval = TimeSpan.FromSeconds(secsToNextMin);
            _tickTimer.Start();
        }
    }

    private void OnViewModelLoadedStateChanged(object? sender, EventArgs e)
    {
        UpdateTickTimerCadence();
    }

    private void OnWindowVisibilityChanged(object? sender, bool isVisible)
    {
        UpdateTickTimerCadence();
        if (isVisible && _isActivePage)
        {
            UiSafe.Run(() => ViewModel.LoadAsync(), "恢复前台刷新");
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
        // N-08: Midnight rollover immediately reloads Today view & updates lunar/solar header.
        if (!_isActivePage)
        {
            return;
        }

        DispatcherQueue.TryEnqueue(() =>
        {
            if (_isActivePage)
            {
                UiSafe.Run(() => ViewModel.LoadAsync(), "跨日刷新");
            }
        });
    }

    private void QuickAddInput_KeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Enter && ViewModel.CanQuickAdd)
        {
            e.Handled = true;
            UiSafe.Run(() => ViewModel.QuickAddAsync(), "快速添加待办");
        }
    }

    private void NewTaskButton_Click(object sender, RoutedEventArgs e)
    {
        UiSafe.Run(async () =>
        {
            DialogService dialogService = App.Services.GetRequiredService<DialogService>();
            var dialog = new TaskEditorDialog(_repository, _settings);
            if (await dialogService.ShowAsync(dialog, this) is null)
            {
                return;
            }

            if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
            {
                await ViewModel.LoadAsync();
            }
        }, "新建待办");
    }

    private async Task OpenEditDialogAsync(OccurrenceDisplayItem item)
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
            if (dialog.WasDeleted)
            {
                MainWindow.ShowGlobalBanner($"已删除「{item.Title}」。");
            }
        }
    }

    private void OccurrenceBody_Tapped(object sender, TappedRoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            UiSafe.Run(() => OpenEditDialogAsync(item), "编辑任务");
        }
    }

    private void OccurrenceCompleteCheck_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            UiSafe.Run(() => UiSafe.RunOnceAsync($"done:{item.OccurrenceId}", () => ViewModel.MarkDoneAsync(item.OccurrenceId, item.Title), "完成任务"), "完成任务");
        }
    }

    private void OccurrenceSnoozeMenu_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: OccurrenceDisplayItem item } anchor)
        {
            return;
        }

        DateTimeOffset nowLocal = DateTimeOffset.Now;
        string tonightLabel = TodayViewModel.ComputeTonightPresetLabel(nowLocal);
        string tomorrowLabel = TodayViewModel.ComputeTomorrowPresetLabel(nowLocal);

        var menu = new MenuFlyout { Placement = FlyoutPlacementMode.BottomEdgeAlignedRight };

        var m10 = new MenuFlyoutItem { Text = "10 分钟后", Icon = new FontIcon { Glyph = "\uE823" } };
        m10.Click += (_, _) => UiSafe.Run(() => ViewModel.SnoozeMinutesAsync(item.OccurrenceId, 10), "推迟提醒");
        menu.Items.Add(m10);

        var m60 = new MenuFlyoutItem { Text = "1 小时后", Icon = new FontIcon { Glyph = "\uE823" } };
        m60.Click += (_, _) => UiSafe.Run(() => ViewModel.SnoozeMinutesAsync(item.OccurrenceId, 60), "推迟提醒");
        menu.Items.Add(m60);

        var mTonight = new MenuFlyoutItem { Text = tonightLabel, Icon = new FontIcon { Glyph = "\uE708" } };
        mTonight.Click += (_, _) => UiSafe.Run(() => ViewModel.SnoozeTonightAsync(item.OccurrenceId), "推迟提醒");
        menu.Items.Add(mTonight);

        if (!tonightLabel.StartsWith("明早", StringComparison.Ordinal))
        {
            var mTomorrow = new MenuFlyoutItem { Text = tomorrowLabel, Icon = new FontIcon { Glyph = "\uE706" } };
            mTomorrow.Click += (_, _) => UiSafe.Run(() => ViewModel.SnoozeTomorrowMorningAsync(item.OccurrenceId), "推迟提醒");
            menu.Items.Add(mTomorrow);
        }

        menu.ShowAt(anchor);
    }

    private void OccurrenceMoreMenu_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: OccurrenceDisplayItem item } anchor)
        {
            return;
        }

        var menu = new MenuFlyout { Placement = FlyoutPlacementMode.BottomEdgeAlignedRight };

        var editItem = new MenuFlyoutItem { Text = "编辑任务", Icon = new FontIcon { Glyph = "\uE70F" } };
        editItem.Click += (_, _) => UiSafe.Run(() => OpenEditDialogAsync(item), "编辑任务");
        menu.Items.Add(editItem);

        if (!item.IsInbox)
        {
            var skipItem = new MenuFlyoutItem { Text = "跳过本次", Icon = new FontIcon { Glyph = "\uE893" } };
            skipItem.Click += (_, _) => UiSafe.Run(() => ViewModel.MarkSkippedAsync(item.OccurrenceId, item.Title), "跳过任务");
            menu.Items.Add(skipItem);
        }

        menu.Items.Add(new MenuFlyoutSeparator());

        var deleteItem = new MenuFlyoutItem
        {
            Text = "删除任务",
            Icon = new FontIcon { Glyph = "\uE74D", Foreground = ThemeResourceLookup.GetBrush(anchor, "DangerSoftFgBrush") },
            Foreground = ThemeResourceLookup.GetBrush(anchor, "DangerSoftFgBrush")
        };
        deleteItem.Click += (_, _) =>
        {
            ConfirmFlyoutHelper.ShowDestructiveConfirm(
                anchor,
                title: "确认删除此任务？",
                description: $"将删除「{item.Title}」及其后续提醒。",
                confirmText: "确认删除",
                onConfirmedAsync: () => ViewModel.DeleteTaskAsync(item.TaskId, item.Title));
        };
        menu.Items.Add(deleteItem);

        menu.ShowAt(anchor);
    }

    private void OccurrenceReopen_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            UiSafe.Run(() => ViewModel.ReopenAsync(item.OccurrenceId), "恢复待办");
        }
    }

    private void SubtaskCheck_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: SubtaskRowItem sub })
        {
            UiSafe.Run(() => ViewModel.ToggleSubtaskAsync(sub.TaskId, sub.SubtaskId), "更新子任务");
        }
    }

    private void TimerDone_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ActiveTimerDisplayItem item })
        {
            UiSafe.Run(() => UiSafe.RunOnceAsync($"done:{item.OccurrenceId}", () => ViewModel.MarkDoneAsync(item.OccurrenceId, item.Title), "完成计时"), "完成计时");
        }
    }

    private void TimerExtend10_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ActiveTimerDisplayItem item })
        {
            UiSafe.Run(() => ViewModel.ExtendTimerTenMinutesAsync(item.OccurrenceId), "延长计时");
        }
    }
}
