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

    public TodayViewModel ViewModel { get; }

    public TodayPage()
    {
        ViewModel = App.Services.GetRequiredService<TodayViewModel>();
        _orchestrator = App.Services.GetRequiredService<ReminderOrchestratorService>();
        _repository = App.Services.GetRequiredService<TodoRepository>();
        _settings = App.Services.GetRequiredService<AppSettings>();

        InitializeComponent();

        _tickTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        _tickTimer.Tick += (_, _) => ViewModel.TickTimers();
    }

    public static Visibility BoolToVis(bool value) => value ? Visibility.Visible : Visibility.Collapsed;

    public static Visibility BoolToInverseVis(bool value) => value ? Visibility.Collapsed : Visibility.Visible;

    public Task RefreshAsync() => ViewModel.LoadAsync();

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        _orchestrator.RemindersUpdated += OnRemindersUpdated;
        _tickTimer.Start();
        await ViewModel.LoadAsync();
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        _orchestrator.RemindersUpdated -= OnRemindersUpdated;
        _tickTimer.Stop();
    }

    private void OnRemindersUpdated(object? sender, EventArgs e)
    {
        _ = ViewModel.LoadAsync();
    }

    private void QuickAddInput_KeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Enter && ViewModel.CanQuickAdd)
        {
            e.Handled = true;
            _ = ViewModel.QuickAddAsync();
        }
    }

    private async void NewTaskButton_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new TaskEditorDialog(_repository, _settings)
        {
            XamlRoot = XamlRoot,
            RequestedTheme = ActualTheme
        };
        await dialog.ShowAsync();
        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            await ViewModel.LoadAsync();
        }
    }

    private async Task OpenEditDialogAsync(OccurrenceDisplayItem item)
    {
        var dialog = new TaskEditorDialog(_repository, _settings, item.Task)
        {
            XamlRoot = XamlRoot,
            RequestedTheme = ActualTheme
        };
        await dialog.ShowAsync();
        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            await ViewModel.LoadAsync();
            if (dialog.WasDeleted)
            {
                MainWindow.ShowGlobalBanner($"已删除「{item.Title}」。");
            }
        }
    }

    private async void OccurrenceBody_Tapped(object sender, TappedRoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            await OpenEditDialogAsync(item);
        }
    }

    private async void OccurrenceCompleteCheck_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            await ViewModel.MarkDoneAsync(item.OccurrenceId, item.Title);
        }
    }

    private void OccurrenceSnoozeMenu_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: OccurrenceDisplayItem item } anchor)
        {
            return;
        }

        string tonightLabel = TodayViewModel.ComputeTonightPresetLabel(DateTimeOffset.Now);

        var menu = new MenuFlyout { Placement = FlyoutPlacementMode.BottomEdgeAlignedRight };

        var m10 = new MenuFlyoutItem { Text = "10 分钟后", Icon = new FontIcon { Glyph = "\uE823" } };
        m10.Click += async (_, _) => await ViewModel.SnoozeMinutesAsync(item.OccurrenceId, 10);
        menu.Items.Add(m10);

        var m60 = new MenuFlyoutItem { Text = "1 小时后", Icon = new FontIcon { Glyph = "\uE823" } };
        m60.Click += async (_, _) => await ViewModel.SnoozeMinutesAsync(item.OccurrenceId, 60);
        menu.Items.Add(m60);

        var mTonight = new MenuFlyoutItem { Text = tonightLabel, Icon = new FontIcon { Glyph = "\uE708" } };
        mTonight.Click += async (_, _) => await ViewModel.SnoozeTonightAsync(item.OccurrenceId);
        menu.Items.Add(mTonight);

        if (tonightLabel.StartsWith("今晚", StringComparison.Ordinal))
        {
            var mTomorrow = new MenuFlyoutItem { Text = "明早 09:00", Icon = new FontIcon { Glyph = "\uE706" } };
            mTomorrow.Click += async (_, _) => await ViewModel.SnoozeTomorrowMorningAsync(item.OccurrenceId);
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
        editItem.Click += async (_, _) => await OpenEditDialogAsync(item);
        menu.Items.Add(editItem);

        if (!item.IsInbox)
        {
            var skipItem = new MenuFlyoutItem { Text = "跳过本次", Icon = new FontIcon { Glyph = "\uE893" } };
            skipItem.Click += async (_, _) => await ViewModel.MarkSkippedAsync(item.OccurrenceId, item.Title);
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

    private async void OccurrenceReopen_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            await ViewModel.ReopenAsync(item.OccurrenceId);
        }
    }

    private async void SubtaskCheck_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: SubtaskRowItem sub })
        {
            await ViewModel.ToggleSubtaskAsync(sub.TaskId, sub.SubtaskId);
        }
    }

    private async void TimerDone_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ActiveTimerDisplayItem item })
        {
            await ViewModel.MarkDoneAsync(item.OccurrenceId, item.Title);
        }
    }

    private async void TimerExtend10_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ActiveTimerDisplayItem item })
        {
            await ViewModel.ExtendTimerTenMinutesAsync(item.OccurrenceId);
        }
    }
}
