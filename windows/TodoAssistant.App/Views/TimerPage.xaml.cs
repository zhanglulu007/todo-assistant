using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.App.Views;

public sealed partial class TimerPage : Page
{
    private readonly ReminderOrchestratorService _orchestrator;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly DispatcherTimer _tickTimer;

    public TimerViewModel ViewModel { get; }

    public TimerPage()
    {
        ViewModel = App.Services.GetRequiredService<TimerViewModel>();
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

    private async void NewTimerTemplate_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new TaskEditorDialog(_repository, _settings, initialTriggerType: TriggerType.Timer)
        {
            XamlRoot = XamlRoot
        };
        await dialog.ShowAsync();
        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            await ViewModel.LoadAsync();
        }
    }

    private async void StartTemplate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
        {
            await ViewModel.StartTimerAsync(item.TaskId, item.Title);
        }
    }

    private async void EditTemplate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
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

    private async void DeleteTemplate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
        {
            await ViewModel.DeleteTemplateAsync(item.TaskId, item.Title);
        }
    }

    private async void ActiveTimerDone_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ActiveTimerDisplayItem item })
        {
            await ViewModel.CompleteTimerAsync(item.OccurrenceId);
        }
    }

    private async void ActiveTimerSnooze10_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ActiveTimerDisplayItem item })
        {
            await ViewModel.SnoozeTenMinutesAsync(item.OccurrenceId);
        }
    }

    private async void ActiveTimerCancel_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ActiveTimerDisplayItem item })
        {
            await ViewModel.CancelTimerAsync(item.OccurrenceId);
        }
    }

    private async void StarterTemplate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: string raw })
        {
            string[] parts = raw.Split('|');
            if (parts.Length == 2 && int.TryParse(parts[1], out int minutes))
            {
                await ViewModel.CreateStarterTemplateAsync(parts[0], minutes);
            }
        }
    }
}
