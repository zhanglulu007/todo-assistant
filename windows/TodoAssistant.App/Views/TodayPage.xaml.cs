using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Settings;
using Windows.System;

namespace TodoAssistant.App.Views;

public sealed partial class TodayPage : Page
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
        if (e.Key == VirtualKey.Enter)
        {
            e.Handled = true;
            _ = ViewModel.QuickAddAsync();
        }
    }

    private async void NewTaskButton_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new TaskEditorDialog(_repository, _settings)
        {
            XamlRoot = XamlRoot
        };
        await dialog.ShowAsync();
        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            await ViewModel.LoadAsync();
        }
    }

    private async void OccurrenceEdit_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            var dialog = new TaskEditorDialog(_repository, _settings, item.Task)
            {
                XamlRoot = XamlRoot
            };
            await dialog.ShowAsync();
            if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
            {
                await ViewModel.LoadAsync();
            }
        }
    }

    private async void OccurrenceCompleteCheck_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            await ViewModel.MarkDoneAsync(item.OccurrenceId);
        }
    }

    private async void OccurrenceDoneBtn_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            await ViewModel.MarkDoneAsync(item.OccurrenceId);
        }
    }

    private async void OccurrenceSnooze10_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            await ViewModel.SnoozeMinutesAsync(item.OccurrenceId, 10);
        }
    }

    private async void OccurrenceSnooze60_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            await ViewModel.SnoozeMinutesAsync(item.OccurrenceId, 60);
        }
    }

    private async void OccurrenceSnoozeTonight_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            await ViewModel.SnoozeTonightAsync(item.OccurrenceId);
        }
    }

    private async void OccurrenceSkip_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            await ViewModel.MarkSkippedAsync(item.OccurrenceId);
        }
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
            await ViewModel.MarkDoneAsync(item.OccurrenceId);
        }
    }

    private async void TimerSnooze10_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ActiveTimerDisplayItem item })
        {
            await ViewModel.SnoozeMinutesAsync(item.OccurrenceId, 10);
        }
    }
}
